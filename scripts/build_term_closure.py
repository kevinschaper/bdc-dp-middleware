"""Build a release's term_closure rows (catalog.term_closure, hm.term_closure) from Monarch KG.

Each row pairs a term with one of its descendants. A row is kept when either side is one of our
concepts: the concept CURIEs of the packaged VarLib catalogs, plus any --concepts list:

- concept -> every term above it: any KG term can be looked up, and the lookup reaches our
  concepts under it;
- concept -> every term below it: a term too specific for our data can be traced up to the
  concepts that cover it.

The closure is reflexive: every term in the output is also paired with itself, so
`descendant IN (SELECT descendant FROM term_closure WHERE ancestor = :curie)` needs no
`OR concept = :curie`.

Descendant relations come from the Monarch KG closure table, which monarch-ingest builds with
relation-graph over rdfs:subClassOf, part of (BFO:0000050) and has phenotype affecting
(UPHENO:0000001). Concepts the KG doesn't have (OMOP, RxCUI, ATC, ... today) get only their own
row. CURIE prefixes are matched case-insensitively; output keeps the catalog's spelling for our
concepts and the KG's for other terms.

The KG is read in place over HTTPS (DuckDB fetches only what the query needs), so pin a dated
release and record its date as catalog.release.kg_version:

    pip install -r scripts/requirements-term-closure.txt
    python scripts/build_term_closure.py --release 2026.10 \\
        --kg https://storage.googleapis.com/data-public-monarchinitiative/monarch-kg/2026-12-02/monarch-kg.duckdb \\
        --concepts event_concepts.csv --out term_closure.csv --classes-out term_class.csv

then, in each database:

    \\copy catalog.term_closure (release, ancestor, descendant) FROM 'term_closure.csv' CSV HEADER
    \\copy hm.term_closure (release, ancestor, descendant) FROM 'term_closure.csv' CSV HEADER

--classes-out also writes each term's BDC-HM classes (catalog.term.bdchm_class, the criterionType
a cohort criterion on the term needs; BDC-Portal#204). The first rule with an answer decides:

1. concept: the classes the release records the concept under (the CSV's `bdchm_class` column);
2. descendants: the classes of the concepts under the term;
3. category: the term's Biolink category, where it names one class (CATEGORY_CLASSES).

A term with two or more classes gets a row for each; it has no single criterion type, so a
client has to ask which is meant. Terms no rule covers get no row. bdc-search (tis-lab/
monarch-bdc-kg) applies the same rules to its search hits.

--concepts takes a CSV (header `curie`, optionally `bdchm_class`) of concepts to add to the catalogs': pass the
release's `SELECT DISTINCT concept AS curie, source_class AS bdchm_class FROM hm.event`, since events can carry codes more
specific than any catalog concept (type 2 diabetes under diabetes mellitus). Without them, a term
above such a code that isn't itself a concept (cardiovascular disease) wouldn't reach it.
"""
import argparse
import csv
import json
import sys
from pathlib import Path

import duckdb

ROOT = Path(__file__).resolve().parents[1]

# Biolink categories that stand for one BDC-HM class. Others are left out on purpose:
# ChemicalEntity covers drugs and measured analytes alike (cholesterol), and anatomy or
# NamedThing say nothing about the record.
CATEGORY_CLASSES = {
    'biolink:Disease': 'Condition',
    'biolink:PhenotypicFeature': 'Condition',
    'biolink:Drug': 'DrugExposure',
    'biolink:Procedure': 'Procedure',
    'biolink:ClinicalMeasurement': 'MeasurementObservation',
}
CATALOGS = ROOT / 'src/main/resources/harmonized/catalogs/manifest.json'


def catalog_concepts(manifest_path=CATALOGS):
    """The concept CURIEs of every catalog the manifest lists."""
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    curies = set()
    for entry in manifest['catalogs']:
        catalog = json.loads((manifest_path.parent / entry['file']).read_text(encoding='utf-8'))
        curies |= {c['curie'] for c in catalog['concepts']}
    return sorted(curies)


def csv_concepts(path):
    with open(path, newline='', encoding='utf-8') as f:
        return sorted({row['curie'].strip() for row in csv.DictReader(f) if row['curie'].strip()})


def csv_classes(path):
    """{curie: {bdchm_class, ...}} from the CSV's optional `bdchm_class` column."""
    classes = {}
    with open(path, newline='', encoding='utf-8') as f:
        for row in csv.DictReader(f):
            curie, cls = row['curie'].strip(), (row.get('bdchm_class') or '').strip()
            if curie and cls:
                classes.setdefault(curie, set()).add(cls)
    return classes


def key(curie):
    """A CURIE with its prefix upper-cased: how concepts and KG ids are matched."""
    prefix, sep, local = curie.partition(':')
    return prefix.upper() + sep + local


def connect(kg):
    """A DuckDB connection with the KG database at `kg` (a path or URL) attached as `kg`."""
    con = duckdb.connect()
    if kg.startswith(('http://', 'https://')):
        con.execute('INSTALL httpfs; LOAD httpfs')
    quoted = kg.replace("'", "''")  # ATTACH takes no bound parameters
    con.execute(f"ATTACH '{quoted}' AS kg (READ_ONLY)")
    return con


def build(kg, concepts):
    """Sorted (ancestor, descendant) rows for these concepts, from the KG database at `kg`."""
    by_key = {}
    for curie in concepts:
        if not curie or curie == 'N/A':
            continue
        if by_key.setdefault(key(curie), curie) != curie:
            raise ValueError(f'{curie} and {by_key[key(curie)]} differ only in prefix case')
    con = connect(kg)
    con.execute('CREATE TEMP TABLE concept (k VARCHAR PRIMARY KEY, curie VARCHAR)')
    con.executemany('INSERT INTO concept VALUES (?, ?)', list(by_key.items()))
    norm = ("CASE WHEN strpos({0}, ':') > 0 THEN upper(split_part({0}, ':', 1)) || substr({0}, strpos({0}, ':'))"
            " ELSE upper({0}) END")
    rows = con.execute(f"""
        WITH related AS (
            SELECT DISTINCT
                coalesce(a.curie, cl.object_id) AS ancestor,
                coalesce(d.curie, cl.subject_id) AS descendant
            FROM kg.closure cl
            LEFT JOIN concept a ON a.k = {norm.format('cl.object_id')}
            LEFT JOIN concept d ON d.k = {norm.format('cl.subject_id')}
            WHERE a.k IS NOT NULL OR d.k IS NOT NULL
        ),
        terms AS (
            SELECT ancestor AS term FROM related
            UNION SELECT descendant FROM related
            UNION SELECT curie FROM concept
        )
        SELECT ancestor, descendant FROM related
        UNION
        SELECT term, term FROM terms
        ORDER BY ancestor, descendant
    """).fetchall()
    con.close()
    return rows


def term_classes(kg, rows, concept_classes):
    """Sorted (term, bdchm_class, basis) rows for every term in `rows` that a rule covers."""
    own = {key(c): set(v) for c, v in concept_classes.items()}
    terms = sorted({t for row in rows for t in row})
    under = {}
    for ancestor, descendant in rows:
        if ancestor != descendant and key(descendant) in own:
            under.setdefault(ancestor, set()).update(own[key(descendant)])
    con = connect(kg)
    con.execute('CREATE TEMP TABLE term (id VARCHAR)')
    con.executemany('INSERT INTO term VALUES (?)', [(t,) for t in terms])
    category = dict(con.execute('SELECT n.id, n.category FROM kg.nodes n JOIN term USING (id)').fetchall())
    con.close()
    out = []
    for t in terms:
        if own.get(key(t)):
            out += [(t, c, 'concept') for c in sorted(own[key(t)])]
        elif under.get(t):
            out += [(t, c, 'descendants') for c in sorted(under[t])]
        elif category.get(t) in CATEGORY_CLASSES:
            out.append((t, CATEGORY_CLASSES[category[t]], 'category'))
    return out


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--release', required=True, help='catalog.release.release, written on every row')
    parser.add_argument('--kg', required=True, help='Monarch KG DuckDB file: a dated release URL or a local path')
    parser.add_argument('--concepts', type=Path,
                        help='CSV with a `curie` column (and optionally `bdchm_class`), added to the packaged catalogs')
    parser.add_argument('--classes-out', type=Path, help='CSV to write: release, curie, bdchm_class, basis')
    parser.add_argument('--out', type=Path, required=True, help='CSV to write: release, ancestor, descendant')
    args = parser.parse_args(argv)
    concepts = sorted(set(catalog_concepts()) | set(csv_concepts(args.concepts) if args.concepts else []))
    rows = build(args.kg, concepts)
    with open(args.out, 'w', newline='', encoding='utf-8') as f:
        out = csv.writer(f)
        out.writerow(['release', 'ancestor', 'descendant'])
        out.writerows((args.release, a, d) for a, d in rows)
    terms = {t for row in rows for t in row}
    if args.classes_out:
        classes = term_classes(args.kg, rows, csv_classes(args.concepts) if args.concepts else {})
        with open(args.classes_out, 'w', newline='', encoding='utf-8') as f:
            out = csv.writer(f)
            out.writerow(['release', 'curie', 'bdchm_class', 'basis'])
            out.writerows((args.release, *row) for row in classes)
        per_term = {}
        for t, c, _ in classes:
            per_term.setdefault(t, set()).add(c)
        print(f'{len(per_term)} of {len(terms)} terms have a class; '
              f'{sum(len(v) > 1 for v in per_term.values())} have more than one', file=sys.stderr)
    related = {t for a, d in rows if a != d for t in (a, d)}
    print(f'{len(rows)} rows, {len(terms)} terms; {len(set(concepts) & related)} of {len(concepts)} '
          f'concepts related to another term, the rest only to themselves', file=sys.stderr)


if __name__ == '__main__':
    main()
