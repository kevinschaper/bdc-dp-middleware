"""hm.public_summary rows, including their facets, served as TotalsSummaryResponse.

Each example row in schema/db/examples/public_summary_rows.json is in database-column form. It is
mapped to a response as study-palette's schema/public-summary-database-mapping.md describes, with
facets copied as summary, and validated against the profile's JSON Schema. The same rows must pass
the table's CHECKs (schema/tests/public_summary_constraints.sql).
"""
import copy
import json
from pathlib import Path

import pytest
import yaml
from jsonschema import Draft202012Validator

from schema.scripts.generate_summary_profiles import json_schema

ROOT = Path(__file__).resolve().parents[2]
ROWS = json.loads((ROOT / "schema" / "db" / "examples" / "public_summary_rows.json").read_text(encoding="utf-8"))
MIN_COUNT = yaml.safe_load((ROOT / "policy" / "disclosure-policy.yaml").read_text(encoding="utf-8"))["counting"]["min_count"]


def response(row):
    """One public_summary row as a response: released values copied, never recomputed."""
    data = {
        "release": row["release"],
        "min_count": MIN_COUNT,
        "count_mode": "OBFUSCATED",
        "count_status": row["total_status"],
        "studies": [{"research_study": study, "count_status": "LISTED"} for study in row["listed_studies"]],
        "suppressed_study_count": row["suppressed_study_count"],
        "summary": row["facets"],
    }
    if row["total_status"] == "REPORTED":
        data["participant_count"] = row["total_count"]
    if row["filter_terms"]:
        data["filter"] = [f"bdcdp:summary/{term}" for term in row["filter_terms"]]
    return data


@pytest.fixture(scope="module")
def totals():
    return Draft202012Validator(json_schema("TotalsSummaryResponse"))


def overview():
    return next(row for row in ROWS if not row["filter_terms"])


@pytest.mark.parametrize("row", ROWS, ids=lambda r: "+".join(r["filter_terms"]) or "overview")
def test_rows_validate(totals, row):
    assert [e.message for e in totals.iter_errors(response(row))] == []


def test_two_term_rows_may_carry_facets():
    """Facets are breakdowns of a row, not terms: max_terms limits filter_terms only."""
    assert any(len(row["filter_terms"]) == 2 and row["facets"] for row in ROWS)


def test_overview_lists_every_contributing_study():
    """overview.studies LISTED_FROM_CATALOG: every study is listed, so none is counted as suppressed."""
    assert overview()["listed_studies"] and overview()["suppressed_study_count"] == 0


def test_unreported_rows_carry_no_facets():
    assert all(row["facets"] == {} for row in ROWS if row["total_status"] != "REPORTED")


def mutate(change):
    row = copy.deepcopy(overview())
    change(row["facets"]["demographics"][0])
    return response(row)


@pytest.mark.parametrize("change", [
    pytest.param(lambda f: f.update(count_mode="EXACT"), id="exact-facet"),
    pytest.param(lambda f: f.pop("count_status"), id="facet-without-status"),
    pytest.param(lambda f: f["values"][0].pop("count_status"), id="value-without-status"),
    pytest.param(lambda f: f["values"][0].pop("participant_count"), id="reported-without-count"),
    pytest.param(lambda f: f["values"][2].update(participant_count=4), id="below-min-count-with-count"),
    pytest.param(lambda f: f["values"][0].update(count_status="LISTED"), id="listed-value"),
    pytest.param(lambda f: f.update(record_count=1180), id="record-count"),
    pytest.param(lambda f: f.update(studies=[{"research_study": "bdcdp:study/one", "participant_count": 12}]),
                 id="per-study-counts"),
    pytest.param(lambda f: f["values"][0].pop("id"), id="value-without-id"),
])
def test_profile_rejects(totals, change):
    assert not totals.is_valid(mutate(change))
