# Branch summary: `feature/policy-driven-min-count`

A review aid for this branch, which builds on `feature/public-summary-overview-db` (see
[README.md](README.md)). Every change is applied to the master files; delete this file when the branch
is merged.

- **Base:** `feature/public-summary-overview-db` at `a180579`
- **Resolves:** item 8 of the duplication review in [README.md](README.md): `min_count` had three
  sources (the policy, `SUMMARY_MIN_COUNT` and `POSTGRES_SEARCH_MIN_COUNT`).

## What changed

| Area | Files | What |
| --- | --- | --- |
| Policy loading | [`DisclosurePolicy`](../src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/policy/DisclosurePolicy.java), [`DisclosurePolicyConfiguration`](../src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/policy/DisclosurePolicyConfiguration.java) | Reads `counting.min_count` and `policy_version` from the packaged policy once, at startup. Startup fails if the file is missing, a value is not an integer, or `min_count` is below the policy schema's floor of 10. |
| Packaging | [`pom.xml`](../pom.xml), [`Dockerfile`](../Dockerfile) | `policy/disclosure-policy.yaml` is packaged into the jar at `policy/disclosure-policy.yaml`; the image build copies it. |
| Elasticsearch summary | `SummaryProperties`, `SummaryResponseMapper`, `SummaryService` | `minCount` removed from `SummaryProperties`; the mapper takes the threshold from `DisclosurePolicy`. |
| Postgres search | `PostgresProperties`, `PostgresSearchService` | `minCount` removed from `PostgresProperties`; the service takes the threshold from `DisclosurePolicy`. |
| Settings | `src/main/resources/application.properties`, `src/test/resources/application.properties` | `summary.min-count` (`SUMMARY_MIN_COUNT`) and `postgres-search.min-count` (`POSTGRES_SEARCH_MIN_COUNT`) removed. Nothing overrides the policy. |
| Tests | `DisclosurePolicyTest`, [`testsupport/TestDisclosurePolicy`](../src/test/java/gov/nih/nhlbi/bdc/dataportal/testsupport/TestDisclosurePolicy.java), summary and Postgres tests | The packaged policy matches the checked-in file; the loader rejects a threshold below 10, missing or non-integer. Unit tests pass a `DisclosurePolicy` with the threshold they used before. The two application tests whose fixtures count 5 add `TestDisclosurePolicy` (`min_count` 1) as a primary bean; it is outside the application's package, so component scanning never loads it. |
| Docs | [`policy/README.md`](../policy/README.md), [`policy/disclosure-policy.yaml`](../policy/disclosure-policy.yaml) | The service reads the policy; changing the threshold means changing the policy and rebuilding. |

## Deployment

Environments that set `SUMMARY_MIN_COUNT` or `POSTGRES_SEARCH_MIN_COUNT` can remove them; they are no
longer read. The threshold every response uses is the packaged policy's `counting.min_count`.

## Verified

- `mvnw test`: 79 tests, no failures; the 2 Postgres integration tests are skipped without a database.
- `SummaryGraphQlTest` failed once in a run before these changes, at an assertion about removed GraphQL
  fields, and passed in four runs after; it looks intermittent.
- `pytest schema/tests` and `linkml-validate` of the policy still pass.
