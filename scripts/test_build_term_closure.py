"""Test build_term_closure against a small local KG database."""

import csv
import tempfile
import unittest
from pathlib import Path

import duckdb

from build_term_closure import build, catalog_concepts, main, term_classes

# disease > cardiovascular disorder > hypertensive disorder > essential hypertension,
# plus a phenotype that affects the heart (closure only), a heart part that the hypertensive
# disorder is located in, and an unrelated gene.
CLOSURE = [
    ('MONDO:2', 'rdfs:subClassOf', 'MONDO:2'),
    ('MONDO:2', 'rdfs:subClassOf', 'MONDO:1'),
    ('MONDO:3', 'rdfs:subClassOf', 'MONDO:3'),
    ('MONDO:3', 'rdfs:subClassOf', 'MONDO:2'),
    ('MONDO:3', 'rdfs:subClassOf', 'MONDO:1'),
    ('MONDO:4', 'rdfs:subClassOf', 'MONDO:3'),
    ('MONDO:4', 'rdfs:subClassOf', 'MONDO:2'),
    ('MONDO:4', 'rdfs:subClassOf', 'MONDO:1'),
    ('HP:9', 'UPHENO:0000001', 'UBERON:1'),
    ('MONDO:3', 'BFO:0000050', 'UBERON:1'),
    ('HGNC:5', 'rdfs:subClassOf', 'SO:1'),
]

NODES = [
    ('MONDO:1', 'biolink:NamedThing'),
    ('MONDO:2', 'biolink:Disease'),
    ('MONDO:3', 'biolink:Disease'),
    ('MONDO:4', 'biolink:Disease'),
    ('HP:9', 'biolink:PhenotypicFeature'),
    ('UBERON:1', 'biolink:AnatomicalEntity'),
    ('HGNC:5', 'biolink:Gene'),
]


class TermClosureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.kg = str(Path(self.temp.name) / 'kg.duckdb')
        con = duckdb.connect(self.kg)
        con.execute('CREATE TABLE closure (subject_id VARCHAR, predicate_id VARCHAR, object_id VARCHAR)')
        con.executemany('INSERT INTO closure VALUES (?, ?, ?)', CLOSURE)
        con.execute('CREATE TABLE nodes (id VARCHAR, category VARCHAR)')
        con.executemany('INSERT INTO nodes VALUES (?, ?)', NODES)
        con.close()

    def rows(self, concepts):
        return set(build(self.kg, concepts))

    def test_rows_with_a_concept_on_either_side_are_kept(self):
        rows = self.rows(['MONDO:2'])
        self.assertIn(('MONDO:1', 'MONDO:2'), rows, 'up: the terms above a concept')
        self.assertIn(('MONDO:2', 'MONDO:4'), rows, 'down: the terms below it')
        self.assertNotIn(('MONDO:1', 'MONDO:3'), rows, 'neither side is a concept')
        self.assertFalse({r for r in rows if 'HGNC:5' in r}, 'unrelated terms are left out')

    def test_the_closure_is_reflexive_for_every_term(self):
        rows = self.rows(['MONDO:2'])
        terms = {t for row in rows for t in row}
        self.assertEqual(terms, {'MONDO:1', 'MONDO:2', 'MONDO:3', 'MONDO:4'})
        self.assertTrue(all((t, t) in rows for t in terms))

    def test_one_lookup_finds_the_concepts_under_any_term(self):
        rows = self.rows(['MONDO:3', 'MONDO:4'])
        under = sorted(d for a, d in rows if a == 'MONDO:1')
        self.assertEqual(under, ['MONDO:1', 'MONDO:3', 'MONDO:4'], '(MONDO:1, MONDO:2) has no concept on either side')

    def test_every_closure_predicate_counts(self):
        self.assertIn(('UBERON:1', 'HP:9'), self.rows(['HP:9']), 'has phenotype affecting')

    def test_concepts_the_kg_lacks_get_only_themselves(self):
        self.assertEqual(self.rows(['OMOP:7', 'RxCUI:9']), {('OMOP:7', 'OMOP:7'), ('RxCUI:9', 'RxCUI:9')})

    def test_prefixes_match_case_insensitively_and_keep_the_concept_spelling(self):
        rows = self.rows(['mondo:3'])
        self.assertIn(('MONDO:1', 'mondo:3'), rows)
        self.assertIn(('mondo:3', 'mondo:3'), rows)
        self.assertNotIn(('MONDO:3', 'MONDO:3'), rows, 'one spelling per term')

    def test_two_spellings_of_one_concept_are_refused(self):
        with self.assertRaisesRegex(ValueError, 'prefix case'):
            build(self.kg, ['MONDO:2', 'mondo:2'])

    def test_the_csv_carries_the_release_on_every_row(self):
        concepts = Path(self.temp.name) / 'concepts.csv'
        concepts.write_text('curie\nMONDO:4\nN/A\n', encoding='utf-8')
        out = Path(self.temp.name) / 'term_closure.csv'
        main(['--release', '2026.10', '--kg', self.kg, '--concepts', str(concepts), '--out', str(out)])
        with open(out, newline='', encoding='utf-8') as f:
            rows = list(csv.DictReader(f))
        self.assertEqual(set(rows[0]), {'release', 'ancestor', 'descendant'})
        self.assertEqual({r['release'] for r in rows}, {'2026.10'})
        self.assertIn({'release': '2026.10', 'ancestor': 'MONDO:1', 'descendant': 'MONDO:4'}, rows)
        self.assertFalse([r for r in rows if 'N/A' in r.values()], 'N/A is not a concept')

    def test_listed_concepts_are_added_to_the_catalogs(self):
        concepts = Path(self.temp.name) / 'concepts.csv'
        concepts.write_text('curie\nMONDO:4\n', encoding='utf-8')
        out = Path(self.temp.name) / 'term_closure.csv'
        main(['--release', '2026.10', '--kg', self.kg, '--concepts', str(concepts), '--out', str(out)])
        with open(out, newline='', encoding='utf-8') as f:
            rows = {(r['ancestor'], r['descendant']) for r in csv.DictReader(f)}
        self.assertIn(('MONDO:0005044', 'MONDO:0005044'), rows, 'a catalog concept')
        self.assertIn(('MONDO:1', 'MONDO:4'), rows, 'a listed concept, reached from a term that is neither')

    def classes(self, concept_classes):
        rows = build(self.kg, list(concept_classes))
        out = {}
        for term, cls, basis in term_classes(self.kg, rows, concept_classes):
            out.setdefault(term, (set(), basis))[0].add(cls)
        return out

    def test_a_concept_keeps_the_classes_it_is_recorded_under(self):
        self.assertEqual(self.classes({'MONDO:3': {'Condition'}})['MONDO:3'], ({'Condition'}, 'concept'))

    def test_a_term_above_concepts_takes_their_classes(self):
        classes = self.classes({'MONDO:3': {'Condition'}})
        self.assertEqual(classes['MONDO:1'], ({'Condition'}, 'descendants'), 'whatever its category')

    def test_a_term_with_no_concept_under_it_falls_back_to_its_category(self):
        classes = self.classes({'MONDO:3': {'Condition'}})
        self.assertEqual(classes['MONDO:4'], ({'Condition'}, 'category'))

    def test_a_term_above_concepts_of_two_classes_gets_both(self):
        classes = self.classes({'MONDO:3': {'Condition'}, 'HP:9': {'MeasurementObservation'}})
        self.assertEqual(classes['UBERON:1'], ({'Condition', 'MeasurementObservation'}, 'descendants'))

    def test_categories_that_name_no_class_give_no_row(self):
        classes = self.classes({'HP:9': set()})
        self.assertNotIn('UBERON:1', classes, 'anatomy, with no classed concept under it')
        self.assertEqual(classes['HP:9'], ({'Condition'}, 'category'), 'a concept with no class recorded')

    def test_the_classes_csv_reads_the_concepts_csv_classes(self):
        concepts = Path(self.temp.name) / 'concepts.csv'
        concepts.write_text('curie,bdchm_class\nMONDO:3,Condition\n', encoding='utf-8')
        out, classes = Path(self.temp.name) / 'term_closure.csv', Path(self.temp.name) / 'term_class.csv'
        main(['--release', '2026.10', '--kg', self.kg, '--concepts', str(concepts), '--out', str(out),
              '--classes-out', str(classes)])
        with open(classes, newline='', encoding='utf-8') as f:
            rows = list(csv.DictReader(f))
        self.assertIn({'release': '2026.10', 'curie': 'MONDO:3', 'bdchm_class': 'Condition', 'basis': 'concept'}, rows)
        self.assertIn({'release': '2026.10', 'curie': 'MONDO:1', 'bdchm_class': 'Condition', 'basis': 'descendants'},
                      rows)

    def test_the_packaged_catalogs_supply_the_default_concepts(self):
        concepts = catalog_concepts()
        self.assertIn('MONDO:0005044', concepts)
        self.assertEqual(len(concepts), len(set(concepts)))


if __name__ == '__main__':
    unittest.main()
