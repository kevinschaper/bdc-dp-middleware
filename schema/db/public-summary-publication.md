# Public summary publication

## Purpose

`hm.public_summary` stores every public answer as released values. This change
adds the overview row and each row's facets, and strengthens publication
integrity. It does not calculate protected counts, approve a disclosure policy
or change the middleware's GraphQL contract.

| Change | Reason |
| --- | --- |
| `filter_terms` cardinality 0..2 | An empty array is the overview row, one per release (the primary key prevents duplicates). One- and two-term And filters keep their meaning. |
| `facets` (`jsonb`) | Each row's facets in the response's class-first shape, so a public response is one row read. Which facets exist and where is policy (`facets`, `public_summary.facets`, `overview.facets`). Facets do not count toward `max_terms`. |
| Facet shape check | `OBFUSCATED`, whole, nonnegative counts; no per-study counts, `record_count` or exact-scope split; no facets on a row whose total is not reported. |
| Canonical term-array check | Prevent mismatches caused by unsorted keys, duplicate terms, NULL/blank/padded IDs, multiple dimensions or unusual array lower bounds. |
| Study-array check | Reject duplicate, NULL/blank/padded study IDs or malformed dimensions. Ordering of a valid study list is not constrained. |
| Nonnegative count checks | Prevent invalid published totals or suppressed-study counts. Existing status/count consistency checks remain. |
| Release checks `public_facets`, `overview_row` | What the table cannot check without the policy and data model: facets match the policy, values match their enum or bins, `min_count` and the remainder rule hold, and there is exactly one overview row. |
| One-time migration and regression SQL | Upgrade existing databases without re-running CREATE TABLE or replacing data. |

No new role grants to api_public or api_search are added. The helper functions
are executable by the rebuild job because they run during INSERT/UPDATE
constraints; they expose no data and are not SECURITY DEFINER.

## Overview semantics

The overview is the row whose `filter_terms` is `ARRAY[]::text[]`, not SQL NULL,
a wildcard, a fake CURIE, or a sum of term rows. Its population is the
release's population: participants in consent groups whose current eligibility
allows discovery counts, including participants with no term postings. It is
built in the same pass as the filtered rows, over the same population, and
takes part in the same difference and complementary suppression checks. It can
be `WITHHELD` or `BELOW_MIN_COUNT`, and then carries no total and no facets.
Missing publication means unavailable, never zero. `catalog.release` in
`bdc_dp_metadata` records the policy version and eligibility fingerprint it
was computed under, so a stale overview is refused rather than served.

## Relation to the response schema

| Database column | Public response field |
| --- | --- |
| total_count | participant_count, when REPORTED |
| total_status | count_status |
| listed_studies | studies entries with research_study and count_status LISTED, without counts |
| suppressed_study_count | suppressed_study_count |
| facets | summary, as stored |
| release | release |
| empty filter_terms | no filter or focus (the overview) |

The response fields `count_status`, `count_mode` and a facet's
`participant_count` are not yet in this repository's `schema/summary.yaml`
(study-palette's current version has them). They must be defined, in the
summary schema or the generated profiles, before these rows can be served.

## Applying the updates

Run [`migrations/001_public_summary_overview.sql`](migrations/001_public_summary_overview.sql)
against `bdc_dp_hm_index`. It changes, inserts and publishes no rows (existing
rows get empty facets); existing invalid rows abort the transaction.
Regression checks:
[`schema/tests/public_summary_constraints.sql`](../tests/public_summary_constraints.sql),
against a disposable initialized database only.
