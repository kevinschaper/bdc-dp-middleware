"""Facts that more than one schema states, checked against their source of truth.

Where a schema can import its source, it does (the ledger's tiers come from the policy schema's
TierNameEnum). Where it cannot, the copy is checked here, or by check_schema.py for enums annotated
copy_of (CountModeEnum in metadata.yaml).

  python -m pytest schema/tests/test_cross_schema.py      (from the repository root)
"""
import re
from functools import lru_cache
from pathlib import Path

import pytest
import yaml

from schema.generate_summary_profiles import TOTAL_STATUSES

ROOT = Path(__file__).resolve().parents[2]
DDL = {name: ROOT / "schema" / "db" / f"{name}.sql" for name in ("hm_index", "metadata")}
MIGRATION_001 = ROOT / "schema" / "db" / "migrations" / "001_public_summary_overview.sql"
TEST_COPIES = ROOT / "src" / "test" / "resources" / "postgres"


@lru_cache(maxsize=None)
def load(*parts):
    return yaml.safe_load((ROOT.joinpath(*parts)).read_text(encoding="utf-8"))


def text(path):
    return Path(path).read_text(encoding="utf-8")


# --- statuses and modes -----------------------------------------------------------------------

def test_public_total_statuses_are_the_profiles_total_statuses():
    """total_status is copied to a response's count_status, so they must be the same values."""
    stored = set(load("schema", "db", "hm_index.yaml")["enums"]["PublicTotalStatusEnum"]["permissible_values"])
    assert stored == set(TOTAL_STATUSES)
    assert stored <= set(load("schema", "summary-profiles.yaml")["enums"]["CountStatusEnum"]["permissible_values"])


def test_count_mode_copy_matches_the_profiles():
    """check_schema.py checks this too; kept here so pytest alone catches it."""
    from schema.tests.check_schema import copies
    assert copies(ROOT / "schema" / "db" / "metadata.yaml") == []


def test_ledger_tiers_are_the_policy_tiers():
    metadata = load("schema", "db", "metadata.yaml")
    assert "../policy" in metadata["imports"]
    assert metadata["classes"]["QueryLedgerEntry"]["attributes"]["tier"]["range"] == "TierNameEnum"
    assert "TierEnum" not in (load("schema", "db", "common.yaml").get("enums") or {})


# --- facets -----------------------------------------------------------------------------------

def sql_facet_classes(sql):
    match = re.search(r"facet_class NOT IN \(([^)]*)\)", sql)
    assert match, "hm.valid_public_facets no longer lists the SummaryFacets slots"
    return set(re.findall(r"'([^']+)'", match.group(1)))


@pytest.mark.parametrize("path", [DDL["hm_index"], MIGRATION_001, TEST_COPIES / "hm_index.sql"],
                         ids=["ddl", "migration-001", "test-copy"])
def test_sql_facet_slots_are_summary_facets(path):
    """hm.public_summary.facets is the response's summary object, keyed by SummaryFacets slots."""
    assert sql_facet_classes(text(path)) == set(load("schema", "summary.yaml")["classes"]["SummaryFacets"]["slots"])


# --- max_terms --------------------------------------------------------------------------------

def public_table_depth():
    """The fixed table holds every filter of up to this many terms: max_terms of the stages reading it."""
    depths = {s["max_terms"] for t in load("policy", "disclosure-policy.yaml")["tiers"]
              for s in t["stages"] if s.get("pool") == "api_public" and "max_terms" in s}
    assert len(depths) == 1, f"stages reading api_public disagree on max_terms: {depths}"
    return depths.pop()


@pytest.mark.parametrize("path", [DDL["hm_index"], MIGRATION_001, TEST_COPIES / "hm_index.sql"],
                         ids=["ddl", "migration-001", "test-copy"])
def test_filter_terms_check_matches_policy_max_terms(path):
    match = re.search(r"CHECK \(cardinality\(filter_terms\) BETWEEN (\d+) AND (\d+)\)", text(path))
    assert match, "the CHECK on filter_terms is missing"
    assert (int(match.group(1)), int(match.group(2))) == (0, public_table_depth())  # 0 is the overview row


def test_filter_terms_model_matches_policy_max_terms():
    slot = load("schema", "db", "hm_index.yaml")["classes"]["PublicSummary"]["attributes"]["filter_terms"]
    assert (slot["minimum_cardinality"], slot["maximum_cardinality"]) == (0, public_table_depth())


# --- pools ------------------------------------------------------------------------------------

def granted_roles():
    roles = set()
    for path in DDL.values():
        for grantees in re.findall(r"\bGRANT\b[^;]*?\bTO\s+([a-z_,\s]+?)\s*;", text(path), re.S):
            roles |= {r.strip() for r in grantees.split(",")}
    return roles


def test_every_pool_is_a_database_role():
    """A stage's pool is the role its queries run as; every one must be granted something."""
    pools = set(load("schema", "policy.yaml")["enums"]["PoolEnum"]["permissible_values"]) - {"none"}
    assert pools, "PoolEnum has no pools"
    assert pools <= granted_roles(), pools - granted_roles()
