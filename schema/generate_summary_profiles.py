"""
Generate the disclosure profiles from the summary schema's facet classes.

summary.yaml describes the data: exact counts, every study, nothing withheld. The fields a release
adds live here instead: how a released count was produced (count_mode), why one is missing
(count_status), the threshold applied (min_count), studies left off the list
(suppressed_study_count), and the figure for consent groups outside a caller's exact scope
(outside_scope). The Disclosed classes add that vocabulary to the summary classes; each profile
then narrows it and declares what it releases. Which tier gets which profile, and the values the
counting rules use, are the disclosure policy's to decide.

    python schema/generate_summary_profiles.py
"""
import json
from pathlib import Path

import yaml

PROFILES = Path(__file__).resolve().parent / "summary-profiles.yaml"
OBFUSCATED = {"required": True, "equals_string": "OBFUSCATED"}
# These inherited BDCHM fields link an aggregate back to individual records.
# Even exact-count profiles are summaries, not participant-data access.
RECORD_LINK_SLOTS = {
    "associated_participant", "associated_person", "associated_visit", "identity",
    "consents", "index_timepoint", "originating_site", "associated_evidence",
}
OUTSIDE_SCOPE = {"range": "ObfuscatedOutsideScope"}
ABSENT = {"value_presence": "ABSENT"}
# A combined figure is reported or says why not; LISTED applies only to study entries.
TOTAL_STATUSES = ["REPORTED", "BELOW_MIN_COUNT", "WITHHELD"]


def status_rule(status, postconditions):
    """Return a rule that applies postconditions when count_status is status."""
    return {"preconditions": {"slot_conditions": {"count_status": {"equals_string": status}}},
            "postconditions": {"slot_conditions": postconditions}}


NO_COUNT = {"participant_count": {"value_presence": "ABSENT"}}
REPORTED_RULE = status_rule("REPORTED", {"participant_count": {"required": True}, "count_mode": {"required": True}})
OMITTED_RULES = [status_rule(status, NO_COUNT) for status in ("LISTED", "BELOW_MIN_COUNT", "WITHHELD")]
# A study entry or contribution with no status is a plain count; with one, the status says whether it is there.
ENTRY_RULES = [
    {"preconditions": {"slot_conditions": {"count_status": {"value_presence": "ABSENT"}}},
     "postconditions": {"slot_conditions": {"participant_count": {"required": True}}}},
    REPORTED_RULE,
    *OMITTED_RULES,
]
# A released total states how it was produced, and a total's status says whether it is there.
TOTAL_RULE = {"preconditions": {"slot_conditions": {"participant_count": {"value_presence": "PRESENT"}}},
              "postconditions": {"slot_conditions": {"count_mode": {"required": True}}}}
TOTAL_RULES = [TOTAL_RULE, REPORTED_RULE, *OMITTED_RULES[1:]]

SLOTS = {
    "min_count": {
        "description": "The counting.min_count of the disclosure policy the response was shaped under.",
        "range": "integer",
        "required": True,
        "minimum_value": 1,
    },
    "suppressed_study_count": {
        "description": "How many matching studies are left off the root study list because their counts are below "
                       "min_count. Not a participant count.",
        "range": "integer",
        "minimum_value": 0,
    },
    "count_mode": {
        "description": "How the released participant count was produced. A label alone does not implement "
                       "obfuscation.",
        "range": "CountModeEnum",
    },
    "count_status": {
        "description": "Whether a count is reported or intentionally omitted.",
        "range": "CountStatusEnum",
    },
    "outside_scope": {
        "description": "The figure for consent groups outside the caller's exact scope.",
        "range": "OutsideScopeCount",
        "inlined": True,
    },
    "consent_group_count": {
        "description": "How many consent groups the figure covers.",
        "range": "integer",
        "minimum_value": 1,
    },
}
ENUMS = {
    "CountModeEnum": {"permissible_values": {
        "EXACT": {"description": "The exact count."},
        "OBFUSCATED": {"description": "Obfuscated as the disclosure policy's counting.noise says."},
    }},
    "CountStatusEnum": {"permissible_values": {
        "REPORTED": {"description": "A participant count is provided."},
        "LISTED": {"description": "Study listed without a count."},
        "BELOW_MIN_COUNT": {"description": "Not reported: below min_count."},
        "WITHHELD": {"description": "Not reported: withheld under the disclosure policy's counting.suppression."},
    }},
}

# Per profile: what each facet summary, and the response itself, may carry; the structural side of RELEASES.
FACETS = {
    "Totals": {
        "record_count": {"value_presence": "ABSENT"},
        "count_mode": OBFUSCATED,
        "studies": {"maximum_cardinality": 0},
    },
    "Breakdown": {
        "record_count": {"value_presence": "ABSENT"},
        "count_mode": OBFUSCATED,
        "studies": {"range": "ObfuscatedContribution"},
    },
    "ExactTotals": {
        "count_mode": {"equals_string": "EXACT"},
        "studies": {"range": "ExactContribution"},
        "outside_scope": OUTSIDE_SCOPE,
    },
    "ExactBreakdown": {},
}
RESPONSES = {
    "Totals": {"studies": {"range": "ListedStudyEntry"}, "count_mode": OBFUSCATED},
    "Breakdown": {"studies": {"range": "ObfuscatedStudyEntry"}, "count_mode": OBFUSCATED},
    "ExactTotals": {
        "studies": {"range": "ExactStudyEntry"},
        "count_mode": {"equals_string": "EXACT"},
        "outside_scope": OUTSIDE_SCOPE,
    },
    "ExactBreakdown": {},
}


def figure(scope, split, mode):
    """One kind of figure a profile releases, and the slot it is released in."""
    if split == "PER_CONSENT_GROUP":
        slot = "studies"
    else:
        slot = "outside_scope" if scope == "OUTSIDE_EXACT_SCOPE" else "participant_count"
    return {"scope": scope, "split": split, "count_mode": mode, "slot": slot}


# What each profile releases: the figures the service computes, for the response and for every
# summary, and nothing else. The service plans its queries from this and fills in the response under
# the disclosure policy's counting rules; the profile class then checks the result.
RELEASES = {
    "Totals": {
        "figures": [figure("ALL", "COMBINED", "OBFUSCATED")],
        "lists_studies": ["ALL"],
    },
    "Breakdown": {
        "figures": [figure("ALL", "COMBINED", "OBFUSCATED"), figure("ALL", "PER_CONSENT_GROUP", "OBFUSCATED")],
        "lists_studies": [],
    },
    "ExactTotals": {
        "figures": [figure("INSIDE_EXACT_SCOPE", "COMBINED", "EXACT"),
                    figure("INSIDE_EXACT_SCOPE", "PER_CONSENT_GROUP", "EXACT"),
                    figure("OUTSIDE_EXACT_SCOPE", "COMBINED", "OBFUSCATED")],
        "lists_studies": ["OUTSIDE_EXACT_SCOPE"],
    },
    "ExactBreakdown": {
        "figures": [figure("INSIDE_EXACT_SCOPE", "PER_CONSENT_GROUP", "EXACT"),
                    figure("OUTSIDE_EXACT_SCOPE", "PER_CONSENT_GROUP", "OBFUSCATED")],
        "lists_studies": [],
    },
}
RELEASE_ENUMS = {
    "ReleaseScopeEnum": {
        "description": "Which consent groups a released figure covers.",
        "permissible_values": {
            "ALL": {"description": "Every consent group counted."},
            "INSIDE_EXACT_SCOPE": {"description": "The caller's exact scope, as the disclosure policy defines it. "
                                                  "The service verifies it before releasing any exact count."},
            "OUTSIDE_EXACT_SCOPE": {"description": "Every consent group counted outside the caller's exact scope."},
        },
    },
    "ReleaseSplitEnum": {
        "description": "Whether a figure is one count across its scope or one per consent group.",
        "permissible_values": {
            "COMBINED": {"description": "One figure across every group in scope, formed as the disclosure "
                                        "policy's counting.totals says, with a count_status."},
            "PER_CONSENT_GROUP": {"description": "One figure per consent group in scope, each with a count_status. "
                                                 "Groups below min_count appear only where the stage's "
                                                 "below_min_count_listing lists them."},
        },
    },
}
LISTING = ("Studies in each scope named in lists_studies have no per-group figure: those whose own count is at "
           "or above min_count are listed with count_status LISTED, and the rest are counted in "
           "suppressed_study_count.")


def release_annotations(profile):
    """Return the release declaration as annotations on a profile's response class."""
    return {"releases": {"value": RELEASES[profile]["figures"]},
            "lists_studies": {"value": RELEASES[profile]["lists_studies"]}}


def declared_usage(profile):
    """
    Return the slot usage that follows from what a profile declares it releases.

    A profile with a combined figure gives every total a count_status; one without has no total, so
    no count, status or mode on the response or its summaries. outside_scope appears only where an
    outside figure is declared.
    """
    slots = {f["slot"] for f in RELEASES[profile]["figures"]}
    if "participant_count" in slots:
        usage = {"count_status": {"required": True}}
    else:
        usage = {"participant_count": ABSENT, "count_status": ABSENT, "count_mode": ABSENT}
    if "outside_scope" not in slots:
        usage["outside_scope"] = ABSENT
    return usage


def split_absent(node):
    """
    Give every ABSENT slot its own clause.

    LinkML writes several ABSENT slots on one class as a single {"not": {"required": [a, b]}},
    which forbids only having all of them at once; each must be forbidden on its own.
    """
    if isinstance(node, list):
        for item in node:
            split_absent(item)
        return
    if not isinstance(node, dict):
        return
    absent = node.get("not")
    if isinstance(absent, dict) and set(absent) == {"required"} and len(absent["required"]) > 1:
        del node["not"]
        node.setdefault("allOf", []).extend({"not": {"required": [name]}} for name in absent["required"])
    for value in list(node.values()):
        split_absent(value)


def json_schema(top_class):
    """
    Compile one profile to JSON Schema, the form responses are validated against.

    include_null=False: by default LinkML lets every optional field be null, and its rules can
    require a field but not forbid null, so a REPORTED count of null would pass. In a profile a
    field that is absent is left out, never written as null. ABSENT slots are then split apart, to
    work around the generator merging them.
    """
    from linkml.generators.jsonschemagen import JsonSchemaGenerator

    schema = json.loads(JsonSchemaGenerator(str(PROFILES), top_class=top_class, not_closed=False,
                                            include_null=False).serialize())
    split_absent(schema)
    return schema


def disclosed(classes, facets):
    """Add the disclosure vocabulary to the summary classes; every profile builds on these."""
    classes["OutsideScopeCount"] = {
        "description": ("The combined figure for consent groups outside the caller's exact scope. It is computed "
                        "and suppressed on its own, and never added to the exact figure for the groups inside."),
        "slots": ["participant_count", "count_mode", "count_status", "consent_group_count"],
        "slot_usage": {"count_status": {"required": True}},
        "rules": [REPORTED_RULE, *OMITTED_RULES[1:]],
    }
    for name, base, what in (("DisclosedStudySummary", "StudySummary", "A study entry"),
                             ("DisclosedContribution", "StudyContribution", "A study contribution")):
        classes[name] = {
            "is_a": base,
            "description": (f"{what} as released: count_status says whether its count is reported, and "
                            "count_mode how a reported count was produced."),
            "slots": ["count_mode", "count_status"],
            "slot_usage": {"participant_count": {"required": False}},
            "rules": ENTRY_RULES,
        }
    ranges = {}
    for slot, base in facets.items():
        name = "Disclosed" + base
        classes[name] = {
            "is_a": base,
            "description": f"A {base} as released. Its total has a count_status and states its count_mode.",
            "slots": ["count_mode", "count_status", "outside_scope"],
            "slot_usage": {"values": {"range": name}, "studies": {"range": "DisclosedContribution"},
                           "count_status": {"equals_string_in": TOTAL_STATUSES}},
            "rules": TOTAL_RULES,
        }
        ranges[slot] = {"range": name}
    classes["DisclosedSummaryFacets"] = {"is_a": "SummaryFacets", "slot_usage": ranges}
    classes["DisclosedSummaryResponse"] = {
        "is_a": "SummaryResponse",
        "description": ("A SummaryResponse shaped under the disclosure policy. Where a released participant_count "
                        "is present on the response or a facet, clients use it; they never sum counts whose "
                        "count_mode is OBFUSCATED. A count, contribution or summary left out is not zero. Every "
                        "profile extends this class."),
        "slots": ["min_count", "suppressed_study_count", "count_mode", "count_status", "outside_scope"],
        "slot_usage": {"studies": {"range": "DisclosedStudySummary"},
                       "summary": {"range": "DisclosedSummaryFacets"},
                       "count_status": {"equals_string_in": TOTAL_STATUSES}},
        "rules": TOTAL_RULES,
    }


def main():
    """Write deterministic LinkML profiles for policy review."""
    from linkml_runtime import SchemaView

    directory = Path(__file__).resolve().parent
    extension = yaml.safe_load((directory / "summary.yaml").read_text())
    schema = {
        "id": "https://w3id.org/tis-lab/study-palette/summary-profiles",
        "name": "study_palette_summary_profiles",
        "description": ("Draft disclosure profiles. summary.yaml describes the data with exact counts; these add "
                        "how each count is released and restrict it to what one profile may contain. Each response "
                        "profile declares, in its releases annotation, the figures the service computes for the "
                        "response and every summary: their scope (ReleaseScopeEnum), split (ReleaseSplitEnum), "
                        "count_mode and slot. " + LISTING + " Responses are validated against JSON Schema "
                        "compiled by generate_summary_profiles.json_schema, which allows no nulls: an absent field "
                        "is left out. Which profile a caller gets, and how counts are protected, is decided by "
                        "policy/disclosure-policy.yaml and enforced by the service."),
        "license": "MIT",
        "prefixes": extension["prefixes"],
        "default_prefix": "palette",
        "imports": ["summary"],
        "slots": SLOTS,
        "enums": {**ENUMS, **RELEASE_ENUMS},
        "classes": {},
    }
    classes = schema["classes"]
    facets = {slot: extension["slots"][slot]["range"] for slot in extension["classes"]["SummaryFacets"]["slots"]}
    disclosed(classes, facets)
    summary_view = SchemaView(str(directory / "summary.yaml"))
    for base in facets.values():
        usage = classes["Disclosed" + base]["slot_usage"]
        for slot in sorted(RECORD_LINK_SLOTS.intersection(summary_view.class_slots(base))):
            usage[slot] = ABSENT
    classes["ListedStudyEntry"] = {
        "is_a": "DisclosedStudySummary",
        "slot_usage": {
            "participant_count": {"value_presence": "ABSENT"},
            "count_status": {"required": True, "equals_string": "LISTED"},
        },
    }
    for name, base in (("ObfuscatedStudyEntry", "DisclosedStudySummary"),
                       ("ObfuscatedContribution", "DisclosedContribution")):
        classes[name] = {"is_a": base, "slot_usage": {
            "count_mode": OBFUSCATED,
            "count_status": {"required": True},
        }}
    classes["ExactStudyEntry"] = {
        "is_a": "DisclosedStudySummary",
        "description": "Exact within scope; a study outside scope is listed without a count.",
        "slot_usage": {
            "count_mode": {"equals_string": "EXACT"},
            "count_status": {"required": True, "equals_string_in": ["REPORTED", "LISTED"]},
        },
    }
    classes["ExactContribution"] = {
        "is_a": "DisclosedContribution",
        "description": "A contribution from a consent group within scope; groups outside it contribute none.",
        "slot_usage": {
            "count_mode": {"required": True, "equals_string": "EXACT"},
            "count_status": {"required": True, "equals_string": "REPORTED"},
        },
    }
    classes["ObfuscatedOutsideScope"] = {
        "is_a": "OutsideScopeCount",
        "slot_usage": {"count_mode": OBFUSCATED},
    }
    for profile in RELEASES:
        declared = declared_usage(profile)
        ranges = {}
        for slot, base in facets.items():
            name = profile + base
            classes[name] = {"is_a": "Disclosed" + base,
                             "slot_usage": {"values": {"range": name}, **declared, **FACETS[profile]}}
            ranges[slot] = {"range": name}
        classes[profile + "SummaryFacets"] = {"is_a": "DisclosedSummaryFacets", "slot_usage": ranges}
        response = {"is_a": "DisclosedSummaryResponse"}
        response["slot_usage"] = {
            **declared,
            **RESPONSES[profile],
            "summary": {"range": profile + "SummaryFacets"},
            "records": ABSENT,
        }
        response["annotations"] = release_annotations(profile)
        classes[profile + "SummaryResponse"] = response
    header = "# Generated by schema/generate_summary_profiles.py.\n"
    PROFILES.write_text(header + yaml.safe_dump(schema, sort_keys=False, width=110))


if __name__ == "__main__":
    main()
