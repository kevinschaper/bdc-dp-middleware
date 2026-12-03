# Marking a release's checks as passed in SQL: `release_check_pass_all.sql`

[`src/main/resources/db/parse/release_check_pass_all.sql`](../src/main/resources/db/parse/release_check_pass_all.sql)
records every release check as passed for one release, **without checking anything**. It
is for development only: it lets the PostgreSQL `search` API serve a release you loaded
locally before the real checks exist.

It's a standalone file. The jar bundles it, but no command runs it.

## Why it exists

Before the PostgreSQL `search` query answers, `PostgresSearchService.checkRelease()`
reads `hm.release_check` for the configured release (`POSTGRES_SEARCH_RELEASE`):

| State of `hm.release_check` for the release | Result |
|---|---|
| any row with `passed = false` | error: `PostgreSQL release has failed validation checks.` |
| a check with no row | error: `PostgreSQL release validation is incomplete.` |
| the nine checks it knows about present and passed | the query runs |

The rebuild job is meant to compute these checks and write the rows. Nothing in this
repo computes them yet, so a release filled with the `parse-*` commands or SQL files
can't be searched until the rows exist. This file writes them.

`PostgresSearchService` still requires the original nine checks. The schema now has
eleven: `public_facets` and `overview_row` were added with `hm.public_summary`. A release
must have all eleven passing to be activated, so the file writes all eleven.

## Don't use it on real releases

`hm.release_check` is the permanent record of what was verified before each release was
served. It isn't partitioned, and `rebuild_job` can't delete from it (see
[schema/db/README.md](../schema/db/README.md#releases)). Rows written by this file claim
checks passed that never ran. Use it only on development servers, for releases that
real users won't see.

## Before you run it

- **The `hm` schema:** `bdc_dp_hm_index` has it (`setup-db hm`).
- **Permissions:** an admin or `bdc_dp_owner` can run it. `rebuild_job` also can, because
  it has `INSERT` and `UPDATE` on `hm.release_check`.
- **The release's data** doesn't have to be loaded. The file doesn't read any other table.

## Running it

The input is a session setting, set with `SET` before the file runs in the same session:

| Setting | Default | Meaning |
|---|---|---|
| `parse.release` | *(required)* | The release whose checks are marked as passed, e.g. `2026.10` |

```bash
psql -v ON_ERROR_STOP=1 -h HOST -d bdc_dp_hm_index -U ADMIN \
     -c "SET parse.release = '2026.10'" \
     -f src/main/resources/db/parse/release_check_pass_all.sql
```

In pgAdmin's Query Tool, run `SET parse.release = '2026.10';` and then the file, or
uncomment and edit the `SET` line near the top of the file. The messages show in the
Messages tab.

The setting lasts for the session. In a session that stays open, as in pgAdmin, set
`parse.release` again before running the file for another release.

## What it does

The whole file is one `DO` block, so it's all or nothing.

1. Checks that `parse.release` is set.
2. Inserts one row per check into `hm.release_check`, with `passed = true`,
   `expected = 0`, `actual = 0` and `checked_at = now()`.
3. If the release already has a row for a check, it overwrites it with those values. A
   re-run just refreshes `checked_at`.

It writes the eleven checks in `hm.release_check`'s `check_name` constraint
(`ReleaseCheckEnum` in [schema/db/hm_index.yaml](../schema/db/hm_index.yaml)):

| Check | What the real check would measure |
|---|---|
| `participant_count` | Participants loaded equal participants in the harmonized files |
| `null_status` | Records with no status, which every status rule excludes |
| `relationship_unmapped` | Condition records whose `relationship_to_participant` isn't a `FamilyRelationshipEnum` value |
| `demography_conflict` | Participants whose Demography records disagree on sex, ethnicity or race |
| `baseline_coverage` | Participants with an `age_at_baseline_days`, per study |
| `unit_inconsistent` | Observation types with more than one unit after UCUM normalization |
| `unit_missing` | Measurement records with `value_numeric` but no unit |
| `quantity_value_conflict` | Measurement records whose `value_decimal` and `value_integer` differ |
| `enum_value_invalid` | Values outside their BDC-HM enum (sex, ethnicity, race, statuses, relationship) |
| `public_facets` | `hm.public_summary` rows whose facets differ from the disclosure policy (facets not named for the row, values outside their enum or bins, counts or remainders below `min_count`, a facet value disagreeing with a row that selects the same participants). Must be 0 |
| `overview_row` | The release has exactly one overview row (empty `filter_terms`) in `hm.public_summary`. Must be 1 |

Nothing fills `hm.public_summary` yet, so `public_facets` and `overview_row` are as
untrue here as the rest: the release has no overview row at all. `expected` and `actual`
are 0 for every check, including `overview_row`.

If the check list changes in `hm_index.yaml` and `hm_index.sql`, change this file too,
and check `PostgresSearchService`'s list.

## Problems

| Case | What happens |
|---|---|
| `parse.release` not set | error: `parse.release is not set`, with the hint `Run SET parse.release = '2026.10'; first.` Nothing is written |
| no `hm.release_check` table | error: `relation "hm.release_check" does not exist`. Run `setup-db hm` first |
| not allowed to write the table | error: `permission denied for table release_check` |

## Output

```
NOTICE:  Recorded 11 release checks as passed for release 2026.10
```

## Undoing it

`rebuild_job` can't delete from `hm.release_check`. An admin or `bdc_dp_owner` can:

```sql
DELETE FROM hm.release_check WHERE release = '2026.10';
```

## How it was tested

There's no automated test. It was checked by hand:

- **Against the current schema:** on a disposable PostgreSQL 16, after `bootstrap.sql`
  and `setup-db`'s `hm_index.sql`, as `rebuild_job`, following `participant_ordinal.sql`
  and `participant_attribute.sql` for the same release. It ran twice; each run reported
  11 checks, and the table held 11 rows for the release, all passed.
- **The missing setting:** without `parse.release`, it stopped with the error above and
  wrote nothing (tested earlier, on PostgreSQL 18, in a rolled-back transaction).
