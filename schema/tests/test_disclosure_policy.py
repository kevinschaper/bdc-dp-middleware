"""Validate policy/disclosure-policy.yaml against schema/app/policy.yaml, and check what LinkML rules cannot.

  pip install -r schema/tests/requirements.txt
  pytest schema/tests/test_disclosure_policy.py

Constraints that span objects, listed in schema/app/policy.yaml's description, are checked by
cross_object_problems() and data_model_problems().
"""
import copy
from collections import Counter
from functools import lru_cache
from pathlib import Path

import pytest
import yaml
from linkml.validator import validate

ROOT = Path(__file__).resolve().parents[2]
SCHEMA = ROOT / "schema" / "app" / "policy.yaml"
POLICY = ROOT / "policy" / "disclosure-policy.yaml"
BDCHM = ROOT / "schema" / "bdchm" / "bdchm.yaml" # the data model facets report
HM_INDEX = ROOT / "schema" / "db" / "hm_index.yaml"  # the database model facets may be computed from
SUMMARY = ROOT / "schema" / "bdchm" / "ext" / "summary.yaml" # the response schema facets are returned in
PROFILES = ROOT / "schema" / "app" / "summary-profiles.yaml"  # the response contract each profile enforces
INERT_STAGE_FIELDS = {"number", "available", "pool", "profile"}
NUMERIC = {"integer", "decimal", "float", "double"}


@lru_cache(maxsize=None)
def load(path):
    return yaml.safe_load(Path(path).read_text(encoding="utf-8"))


def policy():
    return load(POLICY)


def schema_problems(instance):
    """LinkML validation messages for a policy document; empty when it is valid."""
    report = validate(instance, str(SCHEMA), "DisclosurePolicy")
    return [result.message for result in report.results]


def tier(instance, name):
    return next(t for t in instance["tiers"] if t["name"] == name)


def stage(tier_record, number):
    return next(s for s in tier_record["stages"] if s["number"] == number)


def facet(instance, name):
    return next(f for f in instance["facets"] if f["name"] == name)


def cross_object_problems(instance):
    """Constraints within the policy that LinkML rules cannot express, because they span objects."""
    found = []
    names = Counter(t["name"] for t in instance["tiers"])
    found += [f"tier {name} appears {n} times" for name, n in names.items() if n > 1]
    for t in instance["tiers"]:
        numbers = Counter(s["number"] for s in t["stages"])
        found += [f"{t['name']}: stage {n} appears {c} times" for n, c in numbers.items() if c > 1]
        for s in t["stages"]:
            if s.get("available") is False:
                if s.get("pool") != "none" or s.get("profile") != "none":
                    found.append(f"{t['name']} stage {s['number']}: unavailable but has a pool or profile")
                extra = set(s) - INERT_STAGE_FIELDS
                if extra:
                    found.append(f"{t['name']} stage {s['number']}: unavailable but sets {sorted(extra)}")
        if t["name"] != "public" and not any(l.get("limit_type") == "QUERY_BUDGET" for l in t["limits"]):
            found.append(f"{t['name']}: signed in but has no QUERY_BUDGET")
    if instance.get("status") == "approved" and not instance["counting"]["noise"].get("key_reference"):
        found.append("approved policy without noise key_reference")
    if instance["overview"]["obfuscation"] == "TIER":
        if stage(tier(instance, "authorized"), 2)["pool"] != "api_counting":
            found.append("overview obfuscation TIER needs the authorized tier's stage 2 on api_counting")

    declared = Counter(f["name"] for f in instance["facets"])
    found += [f"facet {name} declared {n} times" for name, n in declared.items() if n > 1]
    public = instance["public_summary"]["facets"]
    overview = instance["overview"]["facets"]
    for where, names in (("public_summary", public), ("overview", overview)):
        found += [f"{where}: facet {name} is not declared" for name in names if name not in declared]
        found += [f"{where}: facet {name} listed twice" for name, n in Counter(names).items() if n > 1]
    found += [f"overview: facet {name} is not in public_summary.facets" for name in overview if name not in public]
    return found


def slot_range(model, ref):
    """Range of Class.slot in a LinkML model (attributes, slot_usage, then slots), following is_a."""
    class_name, slot_name = ref.split(".")
    seen = set()
    while class_name and class_name not in seen:
        seen.add(class_name)
        cls = model.get("classes", {}).get(class_name)
        if cls is None:
            return None
        for section in ("attributes", "slot_usage"):
            definition = (cls.get(section) or {}).get(slot_name)
            if definition is not None and (definition or {}).get("range"):
                return definition["range"]
            if definition is not None and section == "attributes":
                return model.get("default_range", "string")
        if slot_name in (cls.get("slots") or []):
            return (model.get("slots", {}).get(slot_name) or {}).get("range", model.get("default_range", "string"))
        class_name = cls.get("is_a")
    return None


def summary_class(response, data_class):
    """The response schema class that returns a data model class as a summary, if any."""
    for name, cls in response.get("classes", {}).items():
        if cls.get("is_a") == data_class and "Summary" in (cls.get("mixins") or []):
            return name, cls
    return None, None


def data_model_problems(instance, bdchm, hm_index, response):
    """Each declared facet's slot and enum exist in the data model, and the response can carry it."""
    found = []
    summarized = set((response.get("enums", {}).get("SummarizedSlotEnum", {}).get("permissible_values") or {}))
    for f in instance["facets"]:
        where = f"facet {f['name']}"
        rng = slot_range(bdchm, f["slot"])
        if rng is None:
            found.append(f"{where}: {f['slot']} is not a slot of the data model")
            continue
        if f["values"] == "ENUM":
            if f.get("enum") not in bdchm.get("enums", {}):
                found.append(f"{where}: enum {f.get('enum')} is not in the data model")
            elif rng != f["enum"]:
                found.append(f"{where}: {f['slot']} ranges over {rng}, not {f['enum']}")
        elif rng not in NUMERIC:
            found.append(f"{where}: binned, but {f['slot']} ranges over {rng}")
        if f.get("computed_from"):
            computed = slot_range(hm_index, f["computed_from"])
            if computed is None:
                found.append(f"{where}: computed_from {f['computed_from']} is not in the database model")
            elif f["values"] == "BINNED" and computed not in NUMERIC:
                found.append(f"{where}: binned, but {f['computed_from']} ranges over {computed}")
        data_class, slot_name = f["slot"].split(".")
        name, cls = summary_class(response, data_class)
        if name is None:
            found.append(f"{where}: the response schema has no summary class for {data_class}")
        elif "summarized_slot" in (cls.get("slots") or []) and slot_name not in summarized:
            found.append(f"{where}: {name} cannot report {slot_name} (not in SummarizedSlotEnum)")
    return found


def with_changes(change):
    """A deep copy of the checked-in policy with one change applied."""
    instance = copy.deepcopy(policy())
    change(instance)
    return instance


def model_problems(instance):
    return data_model_problems(instance, load(BDCHM), load(HM_INDEX), load(SUMMARY))


# --- the checked-in policy --------------------------------------------------------------------

def test_policy_is_valid():
    assert schema_problems(policy()) == []


def test_policy_passes_cross_object_checks():
    assert cross_object_problems(policy()) == []


def test_facets_exist_in_the_data_model():
    assert model_problems(policy()) == []


def test_every_named_profile_exists():
    named = {s["profile"] for t in policy()["tiers"] for s in t["stages"]} - {"none"}
    assert named <= set(load(PROFILES)["classes"])


def test_identity_rule_is_a_bdchm_class():
    assert policy()["counting"]["identity_rule"] in load(BDCHM)["classes"]


# --- schema rules -----------------------------------------------------------------------------

@pytest.mark.parametrize("field", ["facets", "public_summary", "overview"])
def test_section_is_required(field):
    assert schema_problems(with_changes(lambda p: p.pop(field)))


@pytest.mark.parametrize("change", [
    pytest.param(lambda p: p["overview"].update(obfuscation="NONE", study_denominators="OBFUSCATED"),
                 id="obfuscated-denominators-without-noise"),
    pytest.param(lambda p: p["overview"].update(recompute_on=["RELEASE"]), id="single-recompute-trigger"),
    pytest.param(lambda p: p["overview"].update(obfuscation="SOMETIMES"), id="unknown-obfuscation"),
    pytest.param(lambda p: p["overview"].update(publish=True), id="unknown-overview-field"),
    pytest.param(lambda p: facet(p, "age")["bins"].update(width_years=4), id="bins-narrower-than-5"),
    pytest.param(lambda p: facet(p, "age")["bins"].update(open_ended_from=95), id="open-bin-after-90"),
    pytest.param(lambda p: facet(p, "age").pop("bins"), id="binned-without-bins"),
    pytest.param(lambda p: facet(p, "age").update(enum="SexEnum"), id="binned-with-enum"),
    pytest.param(lambda p: facet(p, "sex").pop("enum"), id="enum-without-enum"),
    pytest.param(lambda p: facet(p, "sex").update(bins={"width_years": 10, "open_ended_from": 90}),
                 id="enum-with-bins"),
    pytest.param(lambda p: facet(p, "sex").update(slot="sex"), id="slot-not-class-dot-slot"),
    pytest.param(lambda p: facet(p, "sex").update(values="RANKED"), id="unknown-values"),
    pytest.param(lambda p: p["public_summary"].update(max_facets=2), id="unknown-public-summary-field"),
    # Restrictions on enum-ranged slots, written as any_of so gen-yaml loads the schema.
    pytest.param(lambda p: tier(p, "public")["limits"][0].update(keyed_by="ACCOUNT"), id="public-limit-by-account"),
    pytest.param(lambda p: tier(p, "public")["limits"][0].update(limit_type="QUERY_BUDGET"), id="public-budget"),
    pytest.param(lambda p: tier(p, "public")["overlap_check"].update(scope="PER_ACCOUNT"), id="public-overlap-scope"),
    pytest.param(lambda p: tier(p, "public").update(accountability="RAS_ACCOUNT"), id="public-accountability"),
    pytest.param(lambda p: tier(p, "authenticated").update(accountability="NONE"), id="authenticated-accountability"),
    pytest.param(lambda p: tier(p, "authorized").update(accountability="RAS_ACCOUNT"), id="authorized-accountability"),
    pytest.param(lambda p: stage(tier(p, "public"), 3).update(operators=["all", "any"]), id="public-or"),
    pytest.param(lambda p: stage(tier(p, "public"), 2).update(profile="BreakdownSummaryResponse"),
                 id="public-breakdown"),
    pytest.param(lambda p: stage(tier(p, "authenticated"), 5).update(charts="EXACT_WITHIN_EXACT_SCOPE"),
                 id="authenticated-exact-charts"),
    pytest.param(lambda p: stage(tier(p, "authenticated"), 2).update(profile="ExactTotalsSummaryResponse"),
                 id="authenticated-exact-profile"),
])
def test_schema_rejects(change):
    assert schema_problems(with_changes(change))


@pytest.mark.parametrize("change", [
    pytest.param(lambda p: p["overview"].update(obfuscation="NONE"), id="none-without-denominators"),
    pytest.param(lambda p: p["overview"].update(study_denominators="OBFUSCATED"), id="global-obfuscated-denominators"),
    pytest.param(lambda p: facet(p, "age")["bins"].update(width_years=5, open_ended_from=80), id="bin-floors"),
    pytest.param(lambda p: p["overview"].update(facets=["sex"]), id="overview-fewer-facets"),
])
def test_schema_accepts(change):
    assert schema_problems(with_changes(change)) == []


# --- cross-object checks ----------------------------------------------------------------------

def test_tier_obfuscation_needs_authorized_counting_pool():
    def change(p):
        p["overview"]["obfuscation"] = "TIER"
        stage(tier(p, "authorized"), 2)["pool"] = "api_public"
        stage(tier(p, "authorized"), 2)["profile"] = "TotalsSummaryResponse"
    assert cross_object_problems(with_changes(change))


def test_tier_obfuscation_with_authorized_counting_pool():
    assert cross_object_problems(with_changes(lambda p: p["overview"].update(obfuscation="TIER"))) == []


def test_overview_facets_may_be_fewer_than_public_summary():
    assert cross_object_problems(with_changes(lambda p: p["overview"].update(facets=["sex", "age"]))) == []


@pytest.mark.parametrize("change", [
    pytest.param(lambda p: p["tiers"].append(copy.deepcopy(p["tiers"][0])), id="duplicate-tier"),
    pytest.param(lambda p: tier(p, "public")["stages"].append({"number": 1, "available": False,
                                                                "pool": "none", "profile": "none"}),
                 id="duplicate-stage"),
    pytest.param(lambda p: stage(tier(p, "public"), 0).update(max_terms=2), id="unavailable-stage-sets-field"),
    pytest.param(lambda p: p.update(status="approved"), id="approved-without-key"),
    pytest.param(lambda p: tier(p, "authenticated").update(limits=[]), id="signed-in-without-budget"),
    pytest.param(lambda p: p["facets"].append(copy.deepcopy(p["facets"][0])), id="duplicate-facet"),
    pytest.param(lambda p: p["public_summary"]["facets"].append("income"), id="public-summary-undeclared"),
    pytest.param(lambda p: p["overview"]["facets"].append("income"), id="overview-undeclared"),
    pytest.param(lambda p: p["public_summary"].update(facets=["sex", "age"]), id="overview-outside-public-summary"),
    pytest.param(lambda p: p["overview"]["facets"].append("sex"), id="overview-facet-twice"),
])
def test_cross_object_rejects(change):
    assert cross_object_problems(with_changes(change))


# --- data model checks ------------------------------------------------------------------------

@pytest.mark.parametrize("change", [
    pytest.param(lambda p: facet(p, "sex").update(slot="Demography.gender"), id="unknown-slot"),
    pytest.param(lambda p: facet(p, "sex").update(slot="Household.sex"), id="unknown-class"),
    pytest.param(lambda p: facet(p, "sex").update(enum="SdohEnum"), id="enum-not-in-model"),
    pytest.param(lambda p: facet(p, "sex").update(enum="RaceEnum"), id="enum-not-the-slots-range"),
    pytest.param(lambda p: facet(p, "age").update(slot="Demography.sex"), id="binned-over-an-enum"),
    pytest.param(lambda p: facet(p, "age").update(computed_from="ParticipantAttribute.age_in_days"),
                 id="computed-from-unknown"),
    pytest.param(lambda p: p["facets"].append({"name": "visit", "slot": "Visit.visit_category",
                                               "values": "ENUM", "enum": "VisitCategoryEnum"}),
                 id="no-summary-class-in-response"),
])
def test_data_model_rejects(change):
    assert model_problems(with_changes(change))
