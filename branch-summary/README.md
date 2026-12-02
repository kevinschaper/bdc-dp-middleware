# Branch summary: `feature/public-summary-overview-db`

A review aid for this branch. Every change described here is already applied to the master files
(DDL, models, policy, schemas and READMEs), so a new deployment is built from those alone. When
the branch is merged, delete this folder; nothing else refers to it.

- **Base:** `dev` at `9f49a05` (Merge pull request #33, `191-disclosure-policy-sync`)
- **Commits:** `eb509bb` (published public overviews and summary row validation), `69791de` (policy-defined
  overview and facets), `bbb0de5` (summary profiles synced from study-palette), and the consolidation
  that follows the duplication review below
- **Starting point:** `OVERVIEW_IMPLEMENTATION.md` (steps 1, 2 and the step 6 tests), revised by the
  decisions below

## What changed

| Area | Master files | What |
| --- | --- | --- |
| Policy | [`policy/disclosure-policy.yaml`](../policy/disclosure-policy.yaml), [`schema/policy.yaml`](../schema/policy.yaml), [`policy/README.md`](../policy/README.md) | `policy_version` 2. New `facets` (declared facets, each a data model slot with an enum or bins), `public_summary.facets`, and `overview` (obfuscation, studies, denominators, `facets`, recompute triggers). `counting.public_overview_enabled` removed. `max_terms` says facets don't count toward it. Restrictions on enum-ranged slots in `slot_usage` are written as `any_of`, so `gen-yaml` loads the schema. |
| Public table | [`schema/db/hm_index.sql`](../schema/db/hm_index.sql), [`hm_index.yaml`](../schema/db/hm_index.yaml) | `hm.public_summary`: an overview row (empty `filter_terms`) that lists every contributing study, a `facets` `jsonb` column in the response's shape, integrity checks on keys, study lists, counts and facets. Release checks `public_facets` and `overview_row`. |
| Metadata | [`schema/db/metadata.sql`](../schema/db/metadata.sql), [`metadata.yaml`](../schema/db/metadata.yaml), [`schema/bdchm_governed.yaml`](../schema/bdchm_governed.yaml) | `catalog.release`: `overview_policy_version`, `eligibility_fingerprint`, `overview_computed_at`, and `release_overview_complete`. `discovery_count_eligible` on `ConsentGroupEligibility`, `catalog.consent_group_eligibility` and `catalog.consent_group_current`. The ledger's `tier` takes `TierNameEnum` from the policy schema (`TierEnum` removed from `common.yaml`). |
| Response contract | [`schema/summary.yaml`](../schema/summary.yaml), [`schema/generate_summary_profiles.py`](../schema/generate_summary_profiles.py), [`schema/summary-profiles.yaml`](../schema/summary-profiles.yaml) | Copied from study-palette `193-merge-disclosure-policy` at `6af52b3`; the disclosure fields live in the profiles, and `summary.yaml` describes data only. |
| Docs | [`schema/db/README.md`](../schema/db/README.md) | Facets, the overview, serving a public row, migrations. |
| Tests | [`schema/tests/`](../schema/tests/), [`db-schema-validation.yaml`](../.github/workflows/db-schema-validation.yaml) | `test_disclosure_policy.py`, `test_summary_profiles.py` (upstream), `test_public_summary_rows.py` with [example rows](../schema/db/examples/public_summary_rows.json), `test_cross_schema.py` (facts stated in more than one schema), and SQL regression scripts for both databases. CI runs `pytest schema/tests`. `check_schema.py` reads an enum's values from its `IN (...)` list only, and compares enums annotated `copy_of` with their source. |

**Records, kept after merge:** [`schema/db/migrations/001_public_summary_overview.sql`](../schema/db/migrations/001_public_summary_overview.sql)
(`bdc_dp_hm_index`) and [`002_release_overview.sql`](../schema/db/migrations/002_release_overview.sql)
(`bdc_dp_metadata`) upgrade databases built from the earlier DDL. Every function, grant, constraint
and column in them is also in the master DDL.

**Temporary, delete later:**

- [`scripts/legacy-summary.yaml`](../scripts/legacy-summary.yaml) and its three uses in `scripts/`: the
  earlier `summary.yaml`, which the existing Elasticsearch and Postgres search responses still match.
  Delete once those paths return profile-validated responses (implementation step 5).
- This folder.

## Decisions, in order

1. **The overview's numbers.** First stored on `catalog.release` as the implementation guide proposed,
   replacing `eb509bb`'s empty-filter row. Reversed by decision 3: the overview is the empty-filter row
   of `hm.public_summary` again, and `catalog.release` keeps only what it was computed under.
2. **The policy's overview block** is the guide's, as written, replacing `public_overview_enabled`.
   The draft policy therefore enables a `GLOBAL` overview.
3. **Facets as columns of the public table**, not one-term demographic rows: computed in the same pass
   and over the same population as the row's total, so suppression and the remainder rule have one
   parent. Stored as one `jsonb` column in the response's shape.
4. **Facets are declared in the policy**, each mapped to a data model slot and enum (any enum-ranged
   slot, not only demography). `public_summary.facets` chooses what the table computes;
   `overview.facets` must be within it.
5. **Facets do not count toward `max_terms`**, which limits only `cardinality(filter_terms)`. Two-term
   rows carry facets.
6. **The response contract comes from the summary profiles**, taken from study-palette's
   `193-merge-disclosure-policy` branch unchanged. The existing search paths keep the earlier contract
   (`scripts/legacy-summary.yaml`) until they are replaced.
7. **One record of the overview's studies:** the overview row's `listed_studies`, every contributing
   study whatever its size. `catalog.study.contributing` and `catalog.release.contributing_study_count`
   were dropped.

## Departures from the implementation guide

- No `population_status`, `population_total`, `population_count_mode` or `contributing_study_count` on
  `catalog.release`, no `catalog.study.contributing`, and no `bdcdp:sex/…` naming convention for
  demographic rows: the overview row and `facets` hold them.
- `overview.demographic_facets` and `overview.age_bins` became the policy's declared `facets`, with
  bins on the facet.
- The eligibility fingerprint hashes `discovery_count_eligible`, which the guide assumed and this branch
  adds.
- `pageLoadSnapshot` was already removed before this branch, so implementation step 7 has nothing left,
  and step 5 builds a new service rather than replacing one.

## Verified

- `python schema/tests/check_schema.py`: 0 problems.
- `python -m pytest schema/tests`: every test passes (policy, profiles, public rows, cross-schema).
  The cross-schema and `copy_of` checks were each shown to fail when their source changes.
- `linkml-validate` of the policy; `gen-yaml` of the policy schema and every database model; the
  generated `summary-profiles.yaml` identical to study-palette's.
- The legacy summary checks (`scripts/test_summary_schema.py`, `scripts/validate_summary_schema.py`
  without `--require-generated`).

**Not run:** the SQL regression scripts (`public_summary_constraints.sql`,
`release_overview_constraints.sql`) and the Java PostgreSQL integration tests; they need a database.
The SQL parses.

## Duplication and consolidation

Found while reviewing every schema on the branch.

| # | Duplication | Status |
| --- | --- | --- |
| 1 | Three records of the overview's studies (`catalog.study.contributing`, `catalog.release.contributing_study_count`, the overview row). | **Resolved:** the overview row's `listed_studies` only; `public_summary_overview_lists_every_study` requires `suppressed_study_count` 0 there. |
| 2 | `CountModeEnum` in `metadata.yaml` and the generated profiles. | **Resolved:** the profiles are the source. `metadata.yaml` cannot import them (they and the policy schema both define `min_count`), so it keeps a copy annotated `copy_of`, and `check_schema.py` fails if the values differ. |
| 3 | `PublicTotalStatusEnum` is the profiles' `CountStatusEnum` without `LISTED`. | **Resolved:** described as the profiles' `TOTAL_STATUSES`; `test_cross_schema.py` checks they agree. |
| 4 | `TierEnum` (`common.yaml`) and the policy schema's `TierNameEnum`. | **Resolved:** `metadata.yaml` imports the policy schema; `TierEnum` removed. |
| 5 | The facet shape checked in SQL and in the profile; the SQL lists the `SummaryFacets` slots. | **Resolved (test):** `test_cross_schema.py` compares the SQL's list with `SummaryFacets` in the DDL, migration 001 and the test copy. The two shape checks stay: the database needs its own. |
| 6 | Facet slots named in the policy (`facets[].slot`) and in `SummarizedSlotEnum`. | **Resolved (documented):** `Facet.slot` and both READMEs say the slot's name is the entry's `summarized_slot`; `test_disclosure_policy.py` checks it. |
| 7 | `max_terms: 2` in the policy, the `filter_terms` CHECK and `hm_index.yaml`. | **Resolved (test):** `test_cross_schema.py` compares them; the "change both together" comments now name the test. |
| 8 | `min_count` from the policy, `SUMMARY_MIN_COUNT` and `postgres-search.min-count`. | Open: read it from the policy when the service is built (step 5). |
| 9 | The policy's `discovery_counts` had no database column. | **Resolved:** `discovery_count_eligible`. |
| 10 | Pool names (`PoolEnum`) and database roles. | **Resolved (test):** `test_cross_schema.py` checks every pool but `none` is granted something in the DDL. |
| 11 | READMEs restate rules in the schemas and the example rows. | Open: accepted for readability. |
| 12 | `scripts/legacy-summary.yaml`; `src/test/resources/postgres/*.sql` copy the DDL. | Open: the legacy copy is temporary; the DDL copies could be made by the test bootstrap. `test_cross_schema.py` covers the copy of `hm_index.sql` for the facet list and `max_terms`. |
| 13 | `OverviewStudyCountEnum` and `OverviewStudiesEnum` each have one value. | Open: kept as reviewable settings. |
| 14 | Stage numbers 0–6 in the policy and the ledger's CHECK and model. | Open: not yet tested together. |

## Open items

- Age: the policy reports `Participant.age_at_index` but computes from `age_at_baseline_days`; confirm
  with study-palette. The existing Elasticsearch summary bins differently (`SummaryAgeBins`: 45–55,
  55–65, 65–80, with 365.25-day years against the database's 365).
- The release checks `public_facets` and `overview_row`, the overview computation, and setting
  `discovery_count_eligible` belong to the rebuild job and curation (implementation steps 3 and 4),
  which are not in this repository.
- study-palette's `schema/public-summary-database-mapping.md` still says `summary` is `{}`; add the
  `facets` row there. Its `policy.yaml` also lacks the `any_of` rewrite and the overview and facets
  sections, so the policy schemas now differ between the repositories.
- `gen-yaml schema/summary-profiles.yaml` fails for the same reason the policy schema did
  (`equals_string` on `CountStatusEnum` in `slot_usage`). The file is generated by study-palette's
  generator, copied unchanged, so the fix belongs there: emit those restrictions as `any_of`. JSON
  Schema compilation, which the profile tests use, is unaffected, and CI does not run `gen-yaml` on it.
