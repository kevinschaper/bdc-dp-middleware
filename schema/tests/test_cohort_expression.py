"""The cohort expression model (schema/app/cohort-expression.yaml): its ties to BDC-HM, and the
expressions its JSON Schema accepts and rejects.

Every criterion stands for one BDC-HM class and names that class's slots in exact_mappings, so the
first group of tests checks those names against the pinned BDC-HM (schema/bdchm/bdchm.yaml): a slot
renamed or dropped there fails here. The second group compiles CohortExpression to JSON Schema, the
form an expression is validated in, and checks it on example expressions.

  python -m pytest schema/tests/test_cohort_expression.py      (from the repository root)
"""
import json
from functools import lru_cache
from pathlib import Path

import pytest
import yaml
from jsonschema import Draft201909Validator
from linkml_runtime.utils.schemaview import SchemaView

ROOT = Path(__file__).resolve().parents[2]
MODEL = ROOT / "schema" / "app" / "cohort-expression.yaml"
BDCHM = ROOT / "schema" / "bdchm" / "bdchm.yaml"

# The criteria that stand for a dated BDC-HM record, and so can be an index event or sit in a window.
EVENT_CRITERIA = ["ConditionCriterion", "ProcedureCriterion", "DrugExposureCriterion",
                  "MeasurementObservationCriterion"]
CRITERIA = EVENT_CRITERIA + ["ParticipantCriterion", "DemographyCriterion"]


@lru_cache(maxsize=None)
def model():
    return SchemaView(str(MODEL))


@lru_cache(maxsize=None)
def bdchm():
    return SchemaView(str(BDCHM))


def local(curie):
    prefix, _, name = curie.partition(":")
    assert prefix == "bdchm", curie
    return name


def bdchm_class(criterion):
    """The BDC-HM class a criterion stands for, from its single related_mappings entry."""
    mappings = model().get_class(criterion).related_mappings
    assert len(mappings) == 1, f"{criterion} should map to exactly one BDC-HM class: {mappings}"
    return local(mappings[0])


def mapped_slots(criterion):
    """(criterion slot, BDC-HM slot name) for each slot of the criterion that names a BDC-HM slot."""
    for slot in model().class_induced_slots(criterion):
        for mapping in slot.exact_mappings or []:
            yield slot, local(mapping)


def values(view, enum):
    """An enum's permissible values, with those it inherits and includes, as BDC-HM builds them."""
    found = set(view.get_enum(enum).permissible_values)
    for parent in view.get_enum(enum).inherits or []:
        found |= values(view, parent)
    for include in view.get_enum(enum).include or []:
        found |= set(include.permissible_values or {})
    return found


# --- ties to BDC-HM ---------------------------------------------------------------------------

def test_model_imports_the_pinned_bdchm():
    imported = [(MODEL.parent / f"{name}.yaml").resolve() for name in model().schema.imports
                if not name.startswith("linkml:")]
    assert imported == [BDCHM.resolve()]


@pytest.mark.parametrize("criterion", CRITERIA)
def test_each_criterion_stands_for_a_bdchm_class(criterion):
    assert bdchm_class(criterion) in bdchm().all_classes()


def test_every_concrete_criterion_is_listed_here():
    """A new criterion subclass must be added to CRITERIA so the tests below cover it."""
    concrete = {name for name in model().class_descendants("Criterion", reflexive=False)
                if not model().get_class(name).abstract}
    assert concrete == set(CRITERIA)
    assert {name for name in concrete if "EventCriterion" in model().class_ancestors(name)} == set(EVENT_CRITERIA)


@pytest.mark.parametrize("criterion", CRITERIA)
def test_mapped_slots_are_slots_of_the_mapped_class(criterion):
    """concept -> condition_concept and the like must name a slot the BDC-HM class actually has."""
    own = {slot.name: slot for slot in bdchm().class_induced_slots(bdchm_class(criterion))}
    mapped = list(mapped_slots(criterion))
    assert mapped, f"{criterion} names no BDC-HM slot"
    for slot, name in mapped:
        assert name in own, f"{criterion}.{slot.name} maps to bdchm:{name}, not a slot of {bdchm_class(criterion)}"


@pytest.mark.parametrize("criterion", CRITERIA)
def test_enum_valued_slots_allow_only_values_bdchm_allows(criterion):
    """A criterion's enum may copy or equal the BDC-HM slot's enum, never add a value to it."""
    own = {slot.name: slot for slot in bdchm().class_induced_slots(bdchm_class(criterion))}
    for slot, name in mapped_slots(criterion):
        if not model().get_enum(slot.range) or not bdchm().get_enum(own[name].range):
            continue
        ours = set(model().get_enum(slot.range).permissible_values)
        theirs = values(bdchm(), own[name].range)
        assert ours <= theirs, f"{criterion}.{slot.name}: {sorted(ours - theirs)} not in {own[name].range}"


def test_historical_status_copy_matches_bdchm():
    """HistoricalStatusValuesEnum is materialized from BDC-HM's StatusEnum plus HISTORICAL."""
    ours = set(model().get_enum("HistoricalStatusValuesEnum").permissible_values)
    assert ours == values(bdchm(), "HistoricalStatusEnum")


@pytest.mark.parametrize("criterion", CRITERIA)
def test_multivalued_bdchm_slots_stay_multivalued(criterion):
    """A criterion on a multivalued BDC-HM slot (race) must accept a list, or a value would be lost."""
    own = {slot.name: slot for slot in bdchm().class_induced_slots(bdchm_class(criterion))}
    for slot, name in mapped_slots(criterion):
        if own[name].multivalued:
            assert slot.multivalued, f"{criterion}.{slot.name} must be multivalued like bdchm:{name}"


@pytest.mark.parametrize("criterion", EVENT_CRITERIA)
def test_time_anchors_are_integer_age_slots_of_the_mapped_class(criterion):
    anchor = model().induced_slot("time_anchor", criterion)
    enum = model().get_enum(anchor.range)
    assert enum, f"{criterion}.time_anchor must be limited to an enum"
    own = {slot.name: slot for slot in bdchm().class_induced_slots(bdchm_class(criterion))}
    for text, value in enum.permissible_values.items():
        assert value.meaning == f"bdchm:{text}", f"{anchor.range}.{text} should mean bdchm:{text}"
        assert text in own, f"{anchor.range}.{text} is not a slot of {bdchm_class(criterion)}"
        assert own[text].range == "integer", f"bdchm:{text} is not an age in days"


def test_every_bdchm_curie_names_a_bdchm_element():
    known = set(bdchm().all_classes()) | set(bdchm().all_slots()) | set(bdchm().all_enums())
    curies = []
    for name in model().all_classes(imports=False):
        cls = model().get_class(name)
        curies += list(cls.related_mappings or []) + list(cls.exact_mappings or [])
        for slot in model().class_induced_slots(name):
            curies += list(slot.exact_mappings or []) + list(slot.related_mappings or [])
    for name in model().all_enums(imports=False):
        enum = model().get_enum(name)
        curies += list(enum.see_also or [])
        curies += [value.meaning for value in enum.permissible_values.values() if value.meaning]
    unknown = sorted({c for c in curies if c.startswith("bdchm:") and local(c) not in known})
    assert not unknown, f"not in the pinned BDC-HM: {unknown}"


def test_defaults_are_values_of_their_ranges():
    """An ifabsent default must be a permissible value of an enum range, or true/false for a boolean."""
    for name in model().all_classes(imports=False):
        for slot in model().class_induced_slots(name):
            if slot.ifabsent is None:
                continue
            enum = model().get_enum(slot.range)
            if enum:
                assert slot.ifabsent.startswith("string(") and slot.ifabsent.endswith(")"), (name, slot.name)
                default = slot.ifabsent[len("string("):-1]
                assert default in values(model(), slot.range), \
                    f"{name}.{slot.name}: default {default} is not a value of {slot.range}"
            elif slot.range == "boolean":
                assert str(slot.ifabsent).lower() in {"true", "false"}, (name, slot.name, slot.ifabsent)


def test_defaults_are_written_as_strings():
    """The metamodel types ifabsent as a string: an unquoted `true` breaks linkml-lint and generators,
    though SchemaView quietly turns it into "True"."""
    def walk(node, path):
        if isinstance(node, dict):
            for key, value in node.items():
                if key == "ifabsent":
                    assert isinstance(value, str), f"{'.'.join(path)}.ifabsent is {value!r}; quote it"
                walk(value, path + [str(key)])
        elif isinstance(node, list):
            for item in node:
                walk(item, path)

    walk(yaml.safe_load(MODEL.read_text(encoding="utf-8")), [])


def test_condition_criteria_default_to_the_participant_themself():
    slot = model().induced_slot("relationship_to_participant", "ConditionCriterion")
    assert slot.ifabsent == "string(ONESELF)"


# --- JSON Schema ------------------------------------------------------------------------------

@pytest.fixture(scope="module")
def validator():
    """
    CohortExpression compiled to JSON Schema. top_class is needed because BDC-HM's own tree_root
    would otherwise be the document root; include_null=False so that an absent field is left out
    rather than written as null (null for criterion would also satisfy both arms of exactly_one_of).
    """
    from linkml.generators.jsonschemagen import JsonSchemaGenerator

    schema = json.loads(JsonSchemaGenerator(str(MODEL), top_class="CohortExpression", not_closed=False,
                                            include_null=False).serialize())
    Draft201909Validator.check_schema(schema)
    return Draft201909Validator(schema)


def condition(concept="MONDO:0005148", **extra):
    return {"criterion": {"criterion_type": "ConditionCriterion", "concept": concept, **extra}}


def boolean_expression():
    """Adults with type 2 diabetes, on metformin or with an HbA1c of at least 6.5%, and never a stroke."""
    return {
        "release": "synthetic",
        "criteria": {"group": {
            "all": [
                condition(status=["PRESENT", "HISTORICAL"]),
                {"criterion": {"criterion_type": "ParticipantCriterion", "age_at_index": {"gte_days": 6570}}},
                {"criterion": {"criterion_type": "DemographyCriterion", "sex": ["FEMALE"],
                               "race": ["ASIAN", "BLACK_OR_AFRICAN_AMERICAN"]}},
                {"group": {"any": [
                    {"criterion": {"criterion_type": "DrugExposureCriterion", "concept": "rxnorm:6809",
                                   "status": ["PRESENT"]}},
                    {"criterion": {"criterion_type": "MeasurementObservationCriterion", "concept": "HBA1C",
                                   "value": {"gte": 6.5, "unit": "UOM:percent"}}},
                ]}},
            ],
            "none": [condition("MONDO:0005098", include_descendants=False)],
        }},
    }


def temporal_expression():
    """First type 2 diabetes diagnosis, then a procedure within a year after it, with no insulin before it."""
    return {
        "release": "synthetic",
        "missing_time": "EXCLUDE",
        "criteria": {"criterion": {"criterion_type": "ParticipantCriterion", "age_at_index": {"gte_days": 6570}}},
        "index_event": {"occurrence": "FIRST",
                        "criterion": {"criterion_type": "ConditionCriterion", "concept": "MONDO:0005148",
                                      "time_anchor": "age_at_condition_start"}},
        "inclusion_rules": [
            {"name": "procedure within a year",
             "criteria": {"criterion": {"criterion_type": "ProcedureCriterion", "concept": "OMOP:4230911"}},
             "window": {"start_days_after_index": 0, "end_days_after_index": 365},
             "occurrence": {"at_least": 1}},
            {"name": "no insulin before",
             "criteria": {"criterion": {"criterion_type": "DrugExposureCriterion", "concept": "rxnorm:5856"}},
             "window": {"end_days_after_index": -1},
             "occurrence": {"exactly": 0}},
        ],
    }


def errors(validator, data):
    return [error.message for error in validator.iter_errors(data)]


@pytest.mark.parametrize("example", [boolean_expression, temporal_expression])
def test_examples_validate(validator, example):
    assert errors(validator, example()) == []


@pytest.mark.parametrize("path", sorted((MODEL.parent / "examples").glob("*.yaml")), ids=lambda path: path.name)
def test_example_files_validate(validator, path):
    assert errors(validator, yaml.safe_load(path.read_text(encoding="utf-8"))) == []


@pytest.mark.parametrize("lists", [{"all": [condition()]}, {"none": [condition()]},
                                   {"any": [condition(), condition("MONDO:0005098")]}])
def test_a_group_needs_only_one_list(validator, lists):
    assert errors(validator, {"release": "synthetic", "criteria": {"group": lists}}) == []


def test_minimal_expression_validates(validator):
    assert errors(validator, {"release": "synthetic"}) == []


def test_groups_nest_to_any_depth(validator):
    node = condition()
    for _ in range(10):
        node = {"group": {"all": [node], "none": [condition("MONDO:0005098")]}}
    assert errors(validator, {"release": "synthetic", "criteria": node}) == []


@pytest.mark.parametrize("criterion", CRITERIA)
def test_every_criterion_type_is_accepted(validator, criterion):
    body = {"criterion_type": criterion}
    if criterion in EVENT_CRITERIA:
        body["concept"] = "palette:term"
    assert errors(validator, {"release": "synthetic", "criteria": {"criterion": body}}) == []


@pytest.mark.parametrize("criterion", EVENT_CRITERIA)
def test_every_event_criterion_can_be_an_index_event(validator, criterion):
    data = temporal_expression()
    data["index_event"]["criterion"] = {"criterion_type": criterion, "concept": "palette:term"}
    assert errors(validator, data) == []


def set_path(data, path, value):
    *parents, last = path
    for key in parents:
        data = data[key]
    if value is DELETE:
        del data[last]
    else:
        data[last] = value


DELETE = object()
GROUP = ("criteria", "group")
FIRST = GROUP + ("all", 0, "criterion")
RULE = ("inclusion_rules", 0)

INVALID_BOOLEAN = {
    "no release": [(("release",), DELETE)],
    "unknown top-level field": [(("filters",), {})],
    "null instead of absent": [(("name",), None)],
    "unknown missing_time": [(("missing_time",), "INCLUDE")],
    "node with neither criterion nor group": [(GROUP + ("all", 0), {})],
    "node with both criterion and group": [(GROUP + ("all", 0, "group"), {"all": [condition()]})],
    "any with one member": [(GROUP + ("all", 3, "group", "any"), [condition()])],
    "empty group": [(GROUP + ("all", 3, "group"), {})],
    "group with only empty lists": [(GROUP + ("all", 3, "group"), {"all": [], "none": []})],
    "empty all": [(GROUP + ("all",), [])],
    "empty none": [(GROUP + ("none",), [])],
    "empty any": [(GROUP + ("all", 3, "group", "any"), [])],
    "unknown criterion type": [(FIRST + ("criterion_type",), "VisitCriterion")],
    "abstract criterion type": [(FIRST + ("criterion_type",), "EventCriterion")],
    "event criterion without concept": [(FIRST + ("concept",), DELETE)],
    "condition status not in BDC-HM": [(FIRST + ("status",), ["RESOLVED"])],
    "procedure status HISTORICAL": [(FIRST, {"criterion_type": "ProcedureCriterion", "concept": "palette:p",
                                             "status": ["HISTORICAL"]})],
    "measurement with a status": [(GROUP + ("all", 3, "group", "any", 1, "criterion", "status"), ["PRESENT"])],
    "value range without a unit": [(GROUP + ("all", 3, "group", "any", 1, "criterion", "value", "unit"), DELETE)],
    "unknown family relationship": [(FIRST + ("relationship_to_participant",), "COUSIN")],
    "another class's time anchor": [(FIRST + ("time_anchor",), "age_at_procedure")],
    "sex not in BDC-HM": [(GROUP + ("all", 2, "criterion", "sex"), ["F"])],
    "race not a list": [(GROUP + ("all", 2, "criterion", "race"), "ASIAN")],
    "negative age": [(GROUP + ("all", 1, "criterion", "age_at_index", "gte_days"), -1)],
    "field of another criterion": [(GROUP + ("all", 1, "criterion", "sex"), ["FEMALE"])],
    "include_descendants not boolean": [(FIRST + ("include_descendants",), "no")],
}


@pytest.mark.parametrize("case", INVALID_BOOLEAN)
def test_invalid_boolean_expressions_are_rejected(validator, case):
    data = boolean_expression()
    for path, value in INVALID_BOOLEAN[case]:
        set_path(data, path, value)
    assert errors(validator, data), f"accepted: {case}"


INVALID_TEMPORAL = {
    "inclusion rules without an index event": [(("index_event",), DELETE)],
    "participant criterion as index event": [(("index_event", "criterion"),
                                             {"criterion_type": "ParticipantCriterion"})],
    "demography criterion as index event": [(("index_event", "criterion"),
                                            {"criterion_type": "DemographyCriterion", "sex": ["MALE"]})],
    "index event without a criterion": [(("index_event", "criterion"), DELETE)],
    "unknown index occurrence": [(("index_event", "occurrence"), "ANY")],
    "rule without a name": [(RULE + ("name",), DELETE)],
    "rule without criteria": [(RULE + ("criteria",), DELETE)],
    "rule without an occurrence": [(RULE + ("occurrence",), DELETE)],
    "occurrence with no count": [(RULE + ("occurrence",), {})],
    "occurrence with two counts": [(RULE + ("occurrence",), {"at_least": 1, "at_most": 3})],
    "at_least zero": [(RULE + ("occurrence",), {"at_least": 0})],
    "negative exactly": [(RULE + ("occurrence",), {"exactly": -1})],
    "fractional window": [(RULE + ("window", "start_days_after_index"), 0.5)],
}


@pytest.mark.parametrize("case", INVALID_TEMPORAL)
def test_invalid_temporal_expressions_are_rejected(validator, case):
    data = temporal_expression()
    for path, value in INVALID_TEMPORAL[case]:
        set_path(data, path, value)
    assert errors(validator, data), f"accepted: {case}"


def test_an_index_event_alone_is_allowed(validator):
    """The rule runs one way: inclusion rules need an index event, not the reverse."""
    data = temporal_expression()
    del data["inclusion_rules"]
    assert errors(validator, data) == []

