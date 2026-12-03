# Schema update: the fixed public table, two release checks and the `middleware` role

The schema files in `schema/db/` (`README.md`, `common.yaml`, `hm_index.yaml`,
`hm_index.sql`, `metadata.yaml`, `metadata.sql`) were updated: `hm_index.yaml` went from
version 0.3.0 to 0.4.0. This readme records:

- what changed in the schema;
- what that meant for the SQL files and readmes in this repo, and what was updated;
- what's still left, mainly Java code and tests, which weren't changed.

`bootstrap.sql` and `bootstrap-clean.sql` weren't part of the schema update, but the
new `schema/db/README.md` describes a role model they didn't create, so they were
updated too.

## What changed in the schema

### `bdc_dp_hm_index` (`hm_index.sql`)

| Change | Details |
|---|---|
| New table `hm.public_summary` | The fixed public table, partitioned by release. One row per filter of one or two terms combined with And, plus one overview row with an empty `filter_terms`. It holds released values only: obfuscated totals (`total_status`, `total_count`), `listed_studies`, `suppressed_study_count` and `facets` (`jsonb`, the response's `summary` object). The rebuild job builds it; nothing in this repo fills it yet. |
| Three validation functions | `hm.valid_public_identifiers`, `hm.valid_public_count` and `hm.valid_public_facets`, used by `hm.public_summary`'s `CHECK` constraints. `rebuild_job` may execute them. |
| Two new release checks | `public_facets` (facets match the disclosure policy, must be 0) and `overview_row` (exactly one overview row, must be 1). `hm.release_check.check_name` now allows 11 values. |
| Partition functions | `hm.create_release_partitions` and `hm.retire_release_partitions` also create and drop the release's `hm.public_summary` partition. |
| `api_counting` reads less | No more `SELECT` on all of `hm`: it gets the named tables, and only `release`, `ordinal`, `research_study_id` and `consent_group` of `hm.participant_ordinal`, so no participant IDs. The default privilege that gave it every new table is revoked, and so are grants left on existing `participant_ordinal` partitions. |
| `api_public` reads `hm.public_summary` | Its only table in `hm`. |
| `SET ROLE bdc_dp_owner` | The file now starts with it. |
| Unchanged | The columns of `participant_ordinal`, `participant_attribute`, `study_baseline`, `group_range`, `event`, `term_closure`, `term_member` and `release_check`. Only a comment changed, on `age_at_index_days`. |

### `bdc_dp_metadata` (`metadata.sql`)

| Change | Details |
|---|---|
| `catalog.release` | New columns `overview_policy_version`, `eligibility_fingerprint` and `overview_computed_at`. The constraint `release_overview_complete` requires all three on an `active` release. |
| `catalog.consent_group_eligibility` | New `discovery_count_eligible boolean NOT NULL`. |
| `catalog.consent_group_current` | New column `discovery_count_eligible`, after `eligibility_is_current`. |
| `catalog.term_availability` | Same columns; now documented as a copy of `hm.public_summary`'s one-term rows. |
| `access.query_ledger` | `tier` values are now `public`, `authenticated` and `authorized` (were `public`, `signed_in` and `approved`); `stage` must be between 0 and 6. |
| `common.yaml` | `TierEnum` removed. |
| `SET ROLE bdc_dp_owner` | The file now starts with it. |

### Roles (`schema/db/README.md`)

| Role | Before | Now |
|---|---|---|
| `middleware` | didn't exist | Login role (an app registration), `NOINHERIT`, connection limit 100. It holds nothing itself; each connection pool runs `SET ROLE` to one `api_*` role. |
| `api_search`, `api_counting`, `api_public` | Login roles with their own connection limits and timeouts | Don't log in; reached only by `middleware` through `SET ROLE`. Timeouts are set by the pools. |
| Others | | Unchanged: `deploy_migrations`, `rebuild_job` and `clearinghouse` log in; `bdc_dp_owner` doesn't. |

## What was updated in this repo

### Files changed

| File | Change |
|---|---|
| `src/main/resources/db/hm_index.sql`, `metadata.sql` | Copied from `schema/db/`. `setup-db` runs these copies, and `SetupDbCommandTest` requires them to match. |
| `src/main/resources/db/bootstrap.sql` | Creates `middleware` (`LOGIN`, `NOINHERIT`, limit 100). Makes the `api_*` roles `NOLOGIN` with no connection limit, also on servers bootstrapped earlier. Grants each `api_*` role to `middleware` `WITH INHERIT FALSE, SET TRUE`. Grants `middleware` `CONNECT` on both databases. Keeps the `api_*` `statement_timeout` settings, with a comment that they don't apply through `SET ROLE`. |
| `src/main/resources/db/bootstrap-clean.sql` | Also drops `middleware`. |
| `schema/db/bootstrap.sql`, `bootstrap-clean.sql` | Removed. The copies in `src/main/resources/db/`, which the jar bundles, are now the only ones. |
| `BootstrapCommandTest` | `bundledScriptsAreCopiesOfSchemaDb` removed: there's no `schema/db` copy to compare with. The Javadoc of `BootstrapCommand`, `SetupDbCommand` and `PsqlScript` names `src/main/resources/db/` instead. |
| `SetupDbCommandPgTest`, `ParseParticipantOrdinalCommandPgTest` | Counts updated to the new schema: 9 tables in `hm` (was 8), 6 functions (was 3), 14 partition indexes (was 13), 8 partitions per release (was 7). These run only with `PG_TEST_*` set. |
| `src/main/resources/db/hm_index-enhanced.sql`, `metadata-enhanced.sql` | Removed. They were re-runnable versions of the schema scripts that nothing ran. |
| `src/main/resources/db/parse/release_check_pass_all.sql` | Writes all 11 checks. |
| [`readmes/README-bootstrap.md`](README-bootstrap.md) (moved from `schema/db/`) | The new role table, how `middleware` switches role, Azure steps for the four login roles, and the verification queries. |
| `readmes/README-SQL-RELEASE-CHECK-PASS-ALL.md` | 11 checks, the two new ones described, re-tested. |
| `readmes/README-SQL-PARTICIPANT-ORDINAL.md` | Notes the empty `hm.public_summary` partition. |
| `readmes/README-SETUP-DB.md` | Links to the moved bootstrap readme and script; the section on the removed re-runnable versions is gone. |

### Files that needed no change

- `src/main/resources/db/parse/participant_ordinal.sql` and `participant_attribute.sql`.
  The tables they write didn't change. `rebuild_job` keeps its grants. The only side
  effect is that `hm.create_release_partitions` also creates an empty
  `hm.public_summary` partition.

### Why bootstrap had to change

The schema scripts don't create roles. The new `README.md` and the grant comments in
`metadata.sql` and `hm_index.sql` say the `api_*` roles "are reached by the middleware
login role through SET ROLE", and that role didn't exist. Without the bootstrap change,
the grants would still apply, but nothing would match the documented model.

Two details aren't spelled out in `schema/db/README.md`. The bootstrap follows
PostgreSQL's rules for them:

- **`CONNECT` for `middleware`:** the README says `middleware` has "nothing until it
  switches role". But `CONNECT` is checked against the login role when a session
  starts, and a `NOINHERIT` role doesn't get it from the roles it can switch to. So
  `middleware` is granted `CONNECT` on both databases. It still can't read anything
  without `SET ROLE`.
- **`statement_timeout`:** role settings apply only at login, never on `SET ROLE`, so the
  pools must set the timeout themselves, as the README says. The settings stay on the
  `api_*` roles as a record of each pool's limit. `BootstrapCommandPgTest` also checks
  `api_public`'s.

## How it was tested

On a disposable PostgreSQL 16 container:

1. **Bootstrap:** ran twice on a clean server, and once over a server bootstrapped
   with the previous `bootstrap.sql`. The `api_*` roles ended `NOLOGIN` with no limit,
   and `middleware` was `LOGIN`, `NOINHERIT`, limit 100, with `SET` but no `INHERIT` on
   each `api_*` role. As `middleware`, reading `hm.public_summary` without `SET ROLE`
   was refused, and worked after `SET ROLE api_public`. `SET ROLE api_search` then
   reading `catalog.release` worked.
2. **Schemas:** `metadata.sql` and `hm_index.sql` ran as `deploy_migrations`.
   `api_counting` couldn't read `participant_id`, from the parent or from a partition,
   but could count ordinals.
3. **Parse files:** `participant_ordinal.sql`, `participant_attribute.sql` and
   `release_check_pass_all.sql` (twice) ran as `rebuild_job` on a small source table:
   2 ordinals, 2 attribute rows, 11 passing checks, and a `public_summary_r2026_10`
   partition.
4. **Maven tests:** `./mvnw test` with `PG_TEST_*` pointing at the container: 191
   tests, 2 skipped, 4 failures. All four were Java tests that hard-coded counts from
   the old schema; they've since been updated (see the files changed above), and the
   whole suite passes with every PostgreSQL test enabled. `BootstrapCommandPgTest` and `BootstrapCommandTest`
   passed with the new bootstrap. When the `schema/db` copies were removed, the
   `BootstrapCommandTest` test that compared them with the jar's was removed too.

## What's left

### Java code

- **`PostgresSearchService.CHECKS`:** lists the original nine checks. Add
  `public_facets` and `overview_row` if `search` should require all eleven, as the
  schema does for activation.
- **`api_counting`:** it can no longer read `hm.participant_ordinal.participant_id`.
  The `search` query reads `release`, `ordinal` and `research_study_id`, which are
  allowed. Any filter SQL from `PostgresFilter` that touches `participant_id` would now
  fail.
- **Connections:** anything configured to log in as `api_search`, `api_counting` or
  `api_public` stops working after the new bootstrap. It has to log in as `middleware`
  and run `SET ROLE` (and `SET statement_timeout`) per pool.
- **Tier names:** anything writing `access.query_ledger` must use `authenticated` and
  `authorized` instead of `signed_in` and `approved`.

### Test resources for the PostgreSQL search integration test

`src/test/resources/postgres/hm_index.sql` and `metadata.sql` are a separate,
older copy of the schema (see its `SOURCES.md`). `fixture.sql` inserts the nine
original checks, and `roles.sql` uses its own `dp_search_test` login. They still work
together with today's `PostgresSearchService`. Updating them to the new schema means
`fixture.sql` must insert all eleven checks, because the new `check_name` constraint
and the Java check list must agree. Update the Java list and these files together.

### Upgrading databases built from the earlier DDL

`schema/db/README.md` lists migrations `001_public_summary_overview.sql`,
`002_release_overview.sql` and `003_summary_record_boundaries.sql` in
`schema/db/migrations/`, but that directory isn't in this repo. Until it is, an
existing database is upgraded only by rebuilding it: `bootstrap --bootstrap.clean`,
`bootstrap`, then `setup-db` (development servers only).

### Not touched

- The `schema/db/future/` directory and `schema/db/README.md` itself.
- `schema/db/README.md` links to files that aren't in this repo:
  `schema/summary-profiles.yaml`, `schema/tests/test_public_summary_rows.py`,
  `schema/db/examples/public_summary_rows.json`, `schema/db/migrations/`, and an anchor
  in `future/COHORTS.md` that doesn't exist. They come with the upstream schema files
  and were left as they are.
