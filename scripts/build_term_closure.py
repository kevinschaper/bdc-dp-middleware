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
        --concepts event_concepts.csv --out term_closure.csv

then, in each database:

    \\copy catalog.term_closure (release, ancestor, descendant) FROM 'term_closure.csv' CSV HEADER
    \\copy hm.term_closure (release, ancestor, descendant) FROM 'term_closure.csv' CSV HEADER

--concepts takes a one-column CSV (header `curie`) of concepts to add to the catalogs': pass the
release's `SELECT DISTINCT concept AS curie FROM hm.event`, since events can carry codes more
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


def key(curie):
    """A CURIE with its prefix upper-cased: how concepts and KG ids are matched."""
    prefix, sep, local = curie.partition(':')
    return prefix.upper() + sep + local


def build(kg, concepts):
    """Sorted (ancestor, descendant) rows for these concepts, from the KG database at `kg`."""
    by_key = {}
    for curie in concepts:
        if not curie or curie == 'N/A':
            continue
        if by_key.setdefault(key(curie), curie) != curie:
            raise ValueError(f'{curie} and {by_key[key(curie)]} differ only in prefix case')
    con = duckdb.connect()
    if kg.startswith(('http://', 'https://')):
        con.execute('INSTALL httpfs; LOAD httpfs')
    quoted = kg.replace("'", "''")  # ATTACH takes no bound parameters
    con.execute(f"ATTACH '{quoted}' AS kg (READ_ONLY)")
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


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--release', required=True, help='catalog.release.release, written on every row')
    parser.add_argument('--kg', required=True, help='Monarch KG DuckDB file: a dated release URL or a local path')
    parser.add_argument('--concepts', type=Path, help='CSV with a `curie` column, added to the packaged catalogs')
    parser.add_argument('--out', type=Path, required=True, help='CSV to write: release, ancestor, descendant')
    args = parser.parse_args(argv)
    concepts = sorted(set(catalog_concepts()) | set(csv_concepts(args.concepts) if args.concepts else []))
    rows = build(args.kg, concepts)
    with open(args.out, 'w', newline='', encoding='utf-8') as f:
        out = csv.writer(f)
        out.writerow(['release', 'ancestor', 'descendant'])
        out.writerows((args.release, a, d) for a, d in rows)
    terms = {t for row in rows for t in row}
    related = {t for a, d in rows if a != d for t in (a, d)}
    print(f'{len(rows)} rows, {len(terms)} terms; {len(set(concepts) & related)} of {len(concepts)} '
          f'concepts related to another term, the rest only to themselves', file=sys.stderr)


if __name__ == '__main__':
    main()
