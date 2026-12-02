"""Structural disclosure guarantees for the draft access profiles."""
import copy
import subprocess
import sys
from pathlib import Path

import pytest
import yaml
from jsonschema import Draft202012Validator

from schema.generate_summary_profiles import json_schema

SCHEMA_DIR = Path(__file__).resolve().parent.parent
# The policy's threshold, so these fixtures follow it rather than a copy that can drift.
POLICY = yaml.safe_load((SCHEMA_DIR.parent / 'policy' / 'disclosure-policy.yaml').read_text())
MIN_COUNT = POLICY['counting']['min_count']
TOTALS = {
    'release': 'synthetic', 'min_count': MIN_COUNT, 'count_mode': 'OBFUSCATED', 'count_status': 'REPORTED',
    'participant_count': 1200, 'suppressed_study_count': 2,
    'studies': [{'research_study': 'palette:study_one', 'name': 'Example Study One', 'count_status': 'LISTED'}],
    'summary': {'conditions': [{
        'id': 'palette:condition/t2d', 'condition_concept': 'MONDO:0005148',
        'participant_count': 300, 'count_mode': 'OBFUSCATED', 'count_status': 'REPORTED',
    }]},
}
FACETS = {
    'conditions': {'condition_concept': 'MONDO:0005148'},
    'demographics': {'summarized_slot': 'sex'},
    'participants': {'summarized_slot': 'age_at_index'},
    'procedures': {'procedure_concept': 'palette:procedure'},
    'drug_exposures': {'drug_concept': 'palette:drug', 'exposure_status': 'PRESENT'},
    'measurements': {'observation_type': 'FAST_GLUC_BLD'},
}
TOTAL_STATUSES = ['REPORTED', 'BELOW_MIN_COUNT', 'WITHHELD']


@pytest.fixture(scope='module')
def validators():
    return {name: Draft202012Validator(json_schema(name))
            for name in ['TotalsSummaryResponse', 'BreakdownSummaryResponse', 'ExactTotalsSummaryResponse',
                         'ExactBreakdownSummaryResponse']}


def test_totals_validates(validators):
    assert list(validators['TotalsSummaryResponse'].iter_errors(TOTALS)) == []


@pytest.mark.parametrize('missing', ['min-count', 'root-mode', 'root-status', 'facet-mode', 'facet-status',
                                     'study-status'])
def test_required_disclosure_metadata(validators, missing):
    data = copy.deepcopy(TOTALS)
    facet = data['summary']['conditions'][0]
    if missing == 'min-count':
        del data['min_count']
    elif missing.startswith('root-'):
        del data['count_mode' if missing == 'root-mode' else 'count_status']
    elif missing.startswith('facet-'):
        del facet['count_mode' if missing == 'facet-mode' else 'count_status']
    else:
        del data['studies'][0]['count_status']
    assert not validators['TotalsSummaryResponse'].is_valid(data)


@pytest.mark.parametrize('slot', FACETS)
@pytest.mark.parametrize('violation', ['exact', 'missing', 'record-count', 'contribution', 'nested-exact'])
def test_every_totals_facet_restricts_disclosure(validators, slot, violation):
    data = copy.deepcopy(TOTALS)
    node = dict(id='palette:facet', count_mode='OBFUSCATED', count_status='WITHHELD', **FACETS[slot])
    data['summary'] = {slot: [node]}
    assert validators['TotalsSummaryResponse'].is_valid(data)
    if violation == 'exact':
        node['count_mode'] = 'EXACT'
    elif violation == 'missing':
        del node['count_mode']
    elif violation == 'record-count':
        node['record_count'] = 1
    elif violation == 'contribution':
        node['studies'] = [{'research_study': 'palette:study_one', 'participant_count': 12}]
    else:
        node['values'] = [dict(id='palette:value', count_mode='EXACT', count_status='WITHHELD', **FACETS[slot])]
    assert not validators['TotalsSummaryResponse'].is_valid(data)


@pytest.mark.parametrize('violation', ['root-exact', 'study-count', 'records', 'outside-scope'])
def test_totals_rejects_forbidden_fields(validators, violation):
    data = copy.deepcopy(TOTALS)
    if violation == 'root-exact':
        data['count_mode'] = 'EXACT'
    elif violation == 'study-count':
        data['studies'][0]['participant_count'] = 40
    elif violation == 'records':
        data['records'] = {}
    else:
        data['outside_scope'] = {'count_status': 'WITHHELD', 'count_mode': 'OBFUSCATED', 'consent_group_count': 1}
    assert not validators['TotalsSummaryResponse'].is_valid(data)


# Combined figures: the response total and every facet or value total carry a count_status.

def total_at(data, location):
    """Return the node holding the total at a location: the response itself, or a lone facet in it."""
    if location == 'root':
        return data
    node = dict(id='palette:facet', count_mode='OBFUSCATED', **FACETS[location])
    data['summary'] = {location: [node]}
    return node


@pytest.mark.parametrize('location', ['root', *FACETS])
@pytest.mark.parametrize('status', TOTAL_STATUSES)
def test_combined_figure_status_rules(validators, location, status):
    """REPORTED requires a count; BELOW_MIN_COUNT and WITHHELD forbid one, even a zero."""
    data = copy.deepcopy(TOTALS)
    node = total_at(data, location)
    node['count_status'] = status
    node.pop('participant_count', None)
    if status == 'REPORTED':
        node['participant_count'] = 100
    validator = validators['TotalsSummaryResponse']
    assert validator.is_valid(data)
    if status == 'REPORTED':
        del node['participant_count']
    else:
        node['participant_count'] = 0
    assert not validator.is_valid(data)


@pytest.mark.parametrize('location', ['root', *FACETS])
@pytest.mark.parametrize('status', [None, 'LISTED', 'UNKNOWN'])
def test_combined_figures_require_a_total_status(validators, location, status):
    """A total must say whether it is reported; LISTED applies only to study entries."""
    data = copy.deepcopy(TOTALS)
    node = total_at(data, location)
    node.pop('count_status', None)
    if status is not None:
        node['count_status'] = status
    assert not validators['TotalsSummaryResponse'].is_valid(data)


def test_a_suppressed_total_with_values_says_why(validators):
    """A facet kept for its values states why its own total is missing."""
    data = copy.deepcopy(TOTALS)
    value = dict(id='palette:nested', condition_concept='MONDO:0005148', count_mode='OBFUSCATED',
                 count_status='REPORTED', participant_count=40)
    facet = data['summary']['conditions'][0]
    facet.update(count_status='WITHHELD', values=[value])
    del facet['participant_count']
    assert validators['TotalsSummaryResponse'].is_valid(data)
    del facet['count_status']
    assert not validators['TotalsSummaryResponse'].is_valid(data)


def test_nested_value_status(validators):
    data = copy.deepcopy(TOTALS)
    node = dict(id='palette:nested', condition_concept='MONDO:0005148', count_mode='OBFUSCATED',
                count_status='WITHHELD')
    data['summary']['conditions'][0]['values'] = [node]
    assert validators['TotalsSummaryResponse'].is_valid(data)
    node['participant_count'] = 10
    assert not validators['TotalsSummaryResponse'].is_valid(data)


def published_row(status):
    """A response read from one row of the published public table; see public-summary-database-mapping.md."""
    data = {'release': 'synthetic', 'min_count': MIN_COUNT, 'count_mode': 'OBFUSCATED', 'count_status': status,
            'filter': ['palette:summary/t2d-present'], 'studies': [], 'summary': {}, 'suppressed_study_count': 1}
    if status == 'REPORTED':
        data['participant_count'] = 120
        data['studies'] = [{'research_study': 'palette:study_one', 'name': 'Example Study One',
                            'count_status': 'LISTED'}]
    return data


@pytest.mark.parametrize('status', TOTAL_STATUSES)
def test_published_public_rows_validate(validators, status):
    assert list(validators['TotalsSummaryResponse'].iter_errors(published_row(status))) == []


# No nulls: a REPORTED count is a non-negative integer, and an absent count is left out.

@pytest.mark.parametrize('value', [None, -1])
def test_reported_total_rejects_null_or_negative_count(validators, value):
    data = copy.deepcopy(TOTALS)
    data['participant_count'] = value
    assert not validators['TotalsSummaryResponse'].is_valid(data)


@pytest.mark.parametrize('location', ['root', *FACETS])
def test_null_count_rejected_at_every_level(validators, location):
    data = copy.deepcopy(TOTALS)
    node = total_at(data, location)
    node.update(count_status='REPORTED', participant_count=None)
    assert not validators['TotalsSummaryResponse'].is_valid(data)


def test_nested_null_reported_count_rejected(validators):
    data = copy.deepcopy(TOTALS)
    data['summary']['conditions'][0]['values'] = [{
        'id': 'palette:nested', 'condition_concept': 'MONDO:0005148',
        'count_status': 'REPORTED', 'count_mode': 'OBFUSCATED', 'participant_count': None,
    }]
    assert not validators['TotalsSummaryResponse'].is_valid(data)


@pytest.mark.parametrize('field', ['count_status', 'participant_count'])
def test_withheld_total_rejects_null_fields(validators, field):
    """Absent is written by leaving a field out; null is not a stand-in for it."""
    data = copy.deepcopy(TOTALS)
    data.update(count_status='WITHHELD')
    del data['participant_count']
    data[field] = None
    assert not validators['TotalsSummaryResponse'].is_valid(data)


def breakdown():
    data = copy.deepcopy(TOTALS)
    entry = {'research_study': 'palette:study_one', 'count_status': 'REPORTED',
             'count_mode': 'OBFUSCATED', 'participant_count': 300, 'consent_group': 'palette:study_one/c1'}
    data['studies'] = [entry]
    data['summary']['conditions'][0]['studies'] = [copy.deepcopy(entry)]
    return data


@pytest.mark.parametrize('location', ['root-study', 'contribution'])
@pytest.mark.parametrize('change', ['missing-mode', 'missing-status', 'missing-count', 'exact', 'withheld-count',
                                    'null-count'])
def test_breakdown_entry_rules(validators, location, change):
    data = breakdown()
    validator = validators['BreakdownSummaryResponse']
    assert list(validator.iter_errors(data)) == []
    entry = data['studies'][0] if location == 'root-study' else data['summary']['conditions'][0]['studies'][0]
    if change.startswith('missing-'):
        entry.pop({'missing-mode': 'count_mode', 'missing-status': 'count_status',
                   'missing-count': 'participant_count'}[change])
    elif change == 'exact':
        entry['count_mode'] = 'EXACT'
    elif change == 'withheld-count':
        entry['count_status'] = 'WITHHELD'
    else:
        entry['participant_count'] = None
    assert not validator.is_valid(data)


def test_withheld_entry_has_no_count(validators):
    data = breakdown()
    entry = data['summary']['conditions'][0]['studies'][0]
    entry['count_status'] = 'WITHHELD'
    del entry['participant_count']
    assert validators['BreakdownSummaryResponse'].is_valid(data)


@pytest.mark.parametrize('profile', ['BreakdownSummaryResponse', 'ExactTotalsSummaryResponse'])
@pytest.mark.parametrize('location', ['root', 'facet'])
def test_every_profile_with_a_total_requires_its_status(validators, profile, location):
    data = breakdown() if profile == 'BreakdownSummaryResponse' else exact_totals()
    assert validators[profile].is_valid(data)
    del (data if location == 'root' else data['summary']['conditions'][0])['count_status']
    assert not validators[profile].is_valid(data)


def exact_breakdown():
    """Per-group figures only: Exact Breakdown declares no combined figure, so nothing carries a total."""
    data = breakdown()
    for node in (data, data['summary']['conditions'][0]):
        for key in ('participant_count', 'count_mode', 'count_status'):
            del node[key]
    return data


@pytest.mark.parametrize('violation', [None, 'root-total', 'facet-total', 'root-status', 'outside-scope', 'records'])
def test_exact_breakdown_releases_no_total(validators, violation):
    data = exact_breakdown()
    facet = data['summary']['conditions'][0]
    if violation == 'root-total':
        data.update(participant_count=300, count_mode='EXACT', count_status='REPORTED')
    elif violation == 'facet-total':
        facet.update(participant_count=90, count_mode='OBFUSCATED', count_status='REPORTED')
    elif violation == 'root-status':
        data['count_status'] = 'WITHHELD'
    elif violation == 'outside-scope':
        data['outside_scope'] = {'count_status': 'WITHHELD', 'count_mode': 'OBFUSCATED', 'consent_group_count': 1}
    elif violation == 'records':
        data['records'] = {}
    assert validators['ExactBreakdownSummaryResponse'].is_valid(data) == (violation is None)


def exact_totals():
    """Study one in exact scope; study two outside it, listed, with one obfuscated figure apart."""
    outside = {'count_status': 'REPORTED', 'count_mode': 'OBFUSCATED', 'participant_count': 460,
               'consent_group_count': 1}
    inside = {'research_study': 'palette:study_one', 'consent_group': 'palette:study_one/c1',
              'count_status': 'REPORTED', 'count_mode': 'EXACT', 'participant_count': 300}
    return {
        'release': 'synthetic', 'min_count': MIN_COUNT, 'participant_count': 300, 'count_mode': 'EXACT',
        'count_status': 'REPORTED', 'outside_scope': dict(outside),
        'studies': [dict(inside), {'research_study': 'palette:study_two', 'count_status': 'LISTED'}],
        'summary': {'conditions': [{
            'id': 'palette:condition/t2d', 'condition_concept': 'MONDO:0005148',
            'participant_count': 90, 'count_mode': 'EXACT', 'count_status': 'REPORTED',
            'outside_scope': dict(outside, participant_count=80),
            'studies': [dict(inside, participant_count=90)],
        }]},
    }


def test_exact_totals_validates(validators):
    assert list(validators['ExactTotalsSummaryResponse'].iter_errors(exact_totals())) == []


@pytest.mark.parametrize('violation', [
    'study-count-outside', 'contribution-outside', 'outside-exact', 'root-obfuscated', 'records', 'outside-no-status',
])
def test_exact_totals_gives_nothing_per_study_outside_scope(validators, violation):
    data = exact_totals()
    if violation == 'study-count-outside':
        data['studies'][1].update(count_status='REPORTED', count_mode='OBFUSCATED', participant_count=460)
    elif violation == 'contribution-outside':
        data['summary']['conditions'][0]['studies'].append({
            'research_study': 'palette:study_two', 'count_status': 'REPORTED', 'count_mode': 'OBFUSCATED',
            'participant_count': 80})
    elif violation == 'outside-exact':
        data['outside_scope']['count_mode'] = 'EXACT'
    elif violation == 'root-obfuscated':
        data['count_mode'] = 'OBFUSCATED'
    elif violation == 'records':
        data['records'] = {}
    else:
        del data['summary']['conditions'][0]['outside_scope']['count_status']
    assert not validators['ExactTotalsSummaryResponse'].is_valid(data)


def test_every_profile_declares_what_it_releases():
    """Each response profile declares its figures in the profiles' own vocabulary, in slots it has."""
    from linkml_runtime import SchemaView
    view = SchemaView(str(SCHEMA_DIR / 'summary-profiles.yaml'))
    vocabulary = {name: set(view.get_enum(enum).permissible_values) for name, enum in (
        ('scope', 'ReleaseScopeEnum'), ('split', 'ReleaseSplitEnum'), ('count_mode', 'CountModeEnum'))}
    responses = [c for c in view.all_classes() if view.get_class(c).is_a == 'DisclosedSummaryResponse']
    assert sorted(responses) == sorted(['TotalsSummaryResponse', 'BreakdownSummaryResponse',
                                        'ExactTotalsSummaryResponse', 'ExactBreakdownSummaryResponse'])
    for name in responses:
        annotations = view.get_class(name).annotations
        figures = annotations['releases'].value
        assert figures, name
        for figure in figures:
            assert {k: figure[k] in values for k, values in vocabulary.items()} == dict.fromkeys(vocabulary, True)
            assert figure['slot'] in view.class_slots(name), (name, figure)
        assert set(annotations['lists_studies'].value) <= vocabulary['scope'], name


def test_generator_is_reproducible():
    path = SCHEMA_DIR / 'summary-profiles.yaml'
    before = path.read_text()
    subprocess.run([sys.executable, str(SCHEMA_DIR / 'generate_summary_profiles.py')], check=True)  # noqa: S603
    assert path.read_text() == before


@pytest.mark.parametrize("profile,factory", [
    ("TotalsSummaryResponse", lambda: copy.deepcopy(TOTALS)),
    ("BreakdownSummaryResponse", breakdown),
    ("ExactTotalsSummaryResponse", exact_totals),
    ("ExactBreakdownSummaryResponse", exact_breakdown),
])
@pytest.mark.parametrize("field", ["associated_participant", "associated_visit", "identity", "associated_evidence"])
@pytest.mark.parametrize("nested", [False, True])
def test_summary_profiles_reject_record_links(validators, profile, factory, field, nested):
    data = factory()
    node = data["summary"]["conditions"][0]
    if nested:
        child = copy.deepcopy(node)
        child["id"] = "palette:nested"
        node["values"] = [child]
        node = child
    assert validators[profile].is_valid(data)
    node[field] = [] if field == "associated_evidence" else "participant:secret"
    assert not validators[profile].is_valid(data)


@pytest.mark.parametrize("field,value", [
    ("associated_person", "person:secret"), ("consents", []),
    ("index_timepoint", "timepoint:secret"), ("originating_site", "site:secret"),
])
def test_public_age_summary_rejects_record_links(validators, field, value):
    data = copy.deepcopy(TOTALS)
    data["summary"] = {"participants": [{
        "id": "palette:age", "summarized_slot": "age_at_index",
        "count_mode": "OBFUSCATED", "count_status": "WITHHELD", field: value,
    }]}
    assert not validators["TotalsSummaryResponse"].is_valid(data)
