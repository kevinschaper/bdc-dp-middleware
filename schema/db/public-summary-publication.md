# Public summary publication

## Purpose

The public table already stores totals, statuses and study listings. No new total
columns or a second overview table are needed. This proposal adds a canonical
empty-filter key for a precomputed overview and strengthens publication integrity.
It does not calculate protected counts, approve a disclosure policy or update the
middleware's GraphQL contract.

| Change | Reason |
| --- | --- |
| `filter_terms` cardinality 0..2 | An empty text array identifies one overview per release. The primary key prevents duplicates. One/two-term AND requests retain their meaning. |
| Canonical term-array check | Prevent mismatches caused by unsorted keys, duplicate terms, NULL/blank/padded IDs, multiple dimensions or unusual array lower bounds. |
| Study-array check | Reject duplicate, NULL/blank/padded study IDs or malformed dimensions. Ordering of a valid study list is not constrained. |
| Nonnegative count checks | Prevent invalid published totals or suppressed-study counts. Existing status/count consistency checks remain. |
| Policy `counting.public_overview_enabled` | Explicit publication/serving decision, default false. Storage capability does not automatically enable disclosure. |
| LinkML descriptions/cardinality/minimums | Align the documented model with SQL. Array normalization rules are enforced by SQL/loader validation. |
| One-time migration and regression SQL | Upgrade existing databases without re-running CREATE TABLE or replacing data. |

No new role grants to api_public or api_search are added. A helper function is
executable by the rebuild job because it runs during INSERT/UPDATE constraints;
it does not expose data and is not SECURITY DEFINER. Existing metadata tables,
consent governance and term-resolution logic remain unchanged.

## Overview semantics

The key is `ARRAY[]::text[]`, not SQL NULL, a wildcard, a fake CURIE, or a sum of
term rows. An overview represents the approved public release population, including
participants with no present term postings. The publisher must agree which studies
and consent groups belong in that scope. Counting all loaded records without that
scope decision is not sufficient.

The publisher builds the overall participant-enrollment union, applies the approved
noise/suppression rules and lists eligible studies without counts. Participants are
study enrollments; this does not create cross-study person linkage. Missing age or
demographic observations must not silently remove participants from the overview.

The overview participates in the same global difference/overlap and complementary
suppression checks as every term, pair and published facet. It can be WITHHELD or
BELOW_MIN_COUNT; neither status carries total_count. REPORTED carries the released
value, not the raw exact count. Missing publication means unavailable, never zero.
Do not create an overview by adding noisy totals or by querying participant rows as
api_public. No synthetic row is inserted by the migration.

An empty-key row is optional. The checked-in draft policy keeps
`public_overview_enabled: false`. Do not build or serve it until the policy owners
approve the population, checks and publication decision. For an already issued
policy, use a new policy version rather than changing approved settings in place.
The setting governs this published overview; it does not enable stage 0 sign-in
or lift the two-term maximum for filtered requests.

## Relation to the response schema

| Database column | Proposed public response field |
| --- | --- |
| total_count | participant_count, when REPORTED |
| total_status | count_status |
| listed_studies | studies entries with research_study and count_status LISTED, without counts |
| suppressed_study_count | suppressed_study_count |
| release | release |
| empty filter_terms | no filter/focus in an overview response |

The separate Study Palette proposal uses `PublicSummaryResponse`. The middleware
policy snapshot currently names `TotalsSummaryResponse`. These names must be
reconciled when the response contract is approved; this DB PR deliberately does
not rename profiles or copy the draft response schema into middleware.

The current api_public Java patch rejects an omitted/empty filter and returns a
limited response. It must subsequently adopt the approved response profile and
explicitly allow overview reads only when the policy enables them. The database
migration alone will not enable the UI or expose totals.

## Applying the updates

Here's the script to update the current tables: [Script](migrations/001_public_summary_overview.sql)
