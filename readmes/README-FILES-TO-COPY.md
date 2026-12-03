# Files on this branch that aren't in `dev`, and what to copy

This page lists the files on branch `se/pg-load` that don't exist in `dev`. It's for
deciding which of them to copy by hand into another repository. For each file it gives
its purpose, a link to its detailed readme where there is one, and the files it needs.

## At this point, copy only the `load` command and the SQL files

The branch has six jar commands: `load`, `bootstrap`, `setup-db`,
`parse-participant-ordinal`, `parse-condition-event` and
`parse-measurement-observation-event`. Only `load` is needed now. Everything the other
five do is also done by plain SQL files, run with `psql` or pgAdmin:

| Command | SQL that does the same |
|---|---|
| `bootstrap` | `src/main/resources/db/bootstrap.sql` (and `bootstrap-clean.sql`) |
| `setup-db` | `schema/db/metadata.sql` and `schema/db/hm_index.sql`, which the target repo already has |
| `parse-participant-ordinal` | `src/main/resources/db/parse/participant_ordinal.sql` |
| `parse-condition-event` | `src/main/resources/db/parse/condition_event.sql` |
| `parse-measurement-observation-event` | `src/main/resources/db/parse/measurement_observation_event.sql` |
| *(no command)* | `participant_attribute.sql`, `drug_exposure_event.sql`, `release_check_pass_all.sql` |

`load` has no SQL equivalent: it reads files from disk. The SQL parse files read the
table it fills.

So the recommended set is:

1. the [`load` command](#the-load-command) with its support files and tests;
2. the [SQL files](#sql-files) and their readmes;
3. the [edits to existing files](#edits-to-existing-files) that `load` needs.

The other commands' files are listed under
[Not needed now](#not-needed-now-the-other-commands), in case they're wanted later.

## Which `dev`

The comparison is against `tislab/dev` (the GitHub `dev`) at `94dabc1`. This branch
started from `tislab/dev` at `e5951ae`. The local `dev` branch is older than both, so
don't compare against it.

Files are listed when they were **added on this branch** and **aren't in `tislab/dev`**:
58 files. Fourteen more files are on this branch but not in `dev` only because `dev`
deleted or replaced them after this branch started. Those must not be copied; see
[Not in `dev`, but don't copy](#not-in-dev-but-dont-copy).

To regenerate the lists, with this branch's changes staged:

```bash
git fetch tislab
git diff --cached --name-only --diff-filter=AR tislab/dev | sort > not-in-dev.txt
git diff --cached --name-only --diff-filter=AR "$(git merge-base HEAD tislab/dev)" | sort > added-here.txt
comm -12 not-in-dev.txt added-here.txt   # the files to choose from
comm -23 not-in-dev.txt added-here.txt   # removed by dev later: don't copy
```

## The `load` command

`load` reads YAML, JSON or NDJSON files of objects and stores each object as a `jsonb` row
in `dp_data.json_object`, with its study (the directory the file is in), its type (from
the file name), its id and its file path. The key is `(study, type, id)`.
Details: [README-LOAD.md](README-LOAD.md).

All paths are under `src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/`
(`main/`) or `src/test/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/` (`test/`).

| File | Purpose | Needs |
|---|---|---|
| `main/cli/CliCommand.java` | Base class of every jar command: option parsing helpers, exit codes | — |
| `main/cli/Commands.java` | Registry of commands and `java -jar app.jar COMMAND` dispatch, `help` | `CliCommand`; **imports every command class**: edit it to register `load` only (see [edits](#edits-to-existing-files)) |
| `main/cli/PostgresConnectionOptions.java` | The shared `--db.*` options (host, port, name, user, password from `PGPASSWORD`, port from `PGPORT`) | PostgreSQL JDBC driver at compile scope |
| `main/db/load/JsonObjectLoadCommand.java` | The `load` command: options, exit status | `CliCommand`, `PostgresConnectionOptions`, `JsonObjectLoader`, `JsonObjectPathLoader` |
| `main/db/load/JsonObjectLoader.java` | Reads one file and inserts its objects in batches; creates or upgrades the table | `DatabaseUnavailableException`; `jackson-dataformat-yaml` (already in `dev`'s pom) |
| `main/db/load/JsonObjectPathLoader.java` | Loads files and directories, one file at a time; stops if the database is lost | `JsonObjectLoader`, `DatabaseUnavailableException` |
| `main/db/load/DatabaseUnavailableException.java` | Marks "can't connect", so a load stops instead of failing every file | — |
| `test/cli/CommandsTest.java` | Dispatch and `help` | `Commands`, `CliCommand`; **expects `setup-db` registered**: edit it (see [edits](#edits-to-existing-files)) |
| `test/cli/PostgresConnectionOptionsTest.java` | The `--db.*` options | `PostgresConnectionOptions` |
| `test/db/load/JsonObjectLoadCommandTest.java` | Command-line handling, no database | `Commands`, `CliCommand` |
| `test/db/load/JsonObjectLoaderReadTest.java` | File formats, type and study from the path, no database | `JsonObjectLoader` |
| `test/db/load/JsonObjectPathLoaderTest.java` | Directory walking and failure handling, no database | `JsonObjectPathLoader`, `JsonObjectLoader` |
| `test/db/load/JsonObjectLoaderPgTest.java` | Loads into a real PostgreSQL (opt-in with `PG_TEST_*`) | `spring-jdbc` at test scope; `src/main/resources/data/study_one/` (already in `dev`) |
| `readmes/README-LOAD.md` | How to use `load` | — |

## SQL files

Each one runs in `bdc_dp_hm_index` after `SET parse.release = '...'`, and has a readme.
The parse files read the table `load` fills, in the same database. They use its `type`,
`id`, `data` and `file_path` columns, not `study`. They're one statement each, all or
nothing.

| File | Purpose | Readme | Needs |
|---|---|---|---|
| `src/main/resources/db/bootstrap.sql` | Creates the roles (including `middleware`), both databases and their grants; run once per server by an admin with `psql` | [README-bootstrap.md](README-bootstrap.md) | — |
| `src/main/resources/db/bootstrap-clean.sql` | Drops everything `bootstrap.sql` creates (development servers only) | [README-bootstrap.md](README-bootstrap.md#starting-over-bootstrap-cleansql-development-servers-only) | — |
| `src/main/resources/db/parse/participant_ordinal.sql` | Numbers a release's participants into `hm.participant_ordinal` | [README-SQL-PARTICIPANT-ORDINAL.md](README-SQL-PARTICIPANT-ORDINAL.md) | the `hm` schema; the loaded table |
| `src/main/resources/db/parse/participant_attribute.sql` | Fills `hm.participant_attribute` (sex, ethnicity, race, ages) | [README-SQL-PARTICIPANT-ATTRIBUTE.md](README-SQL-PARTICIPANT-ATTRIBUTE.md) | `participant_ordinal.sql` run first; `hm.study_baseline` for baseline ages (optional) |
| `src/main/resources/db/parse/condition_event.sql` | Fills the `Condition` rows of `hm.event` | [README-SQL-CONDITION-EVENT.md](README-SQL-CONDITION-EVENT.md) | `participant_ordinal.sql` run first |
| `src/main/resources/db/parse/measurement_observation_event.sql` | Fills the `MeasurementObservation` rows of `hm.event` | [README-SQL-MEASUREMENT-OBSERVATION-EVENT.md](README-SQL-MEASUREMENT-OBSERVATION-EVENT.md) | `participant_ordinal.sql` run first |
| `src/main/resources/db/parse/drug_exposure_event.sql` | Fills the `DrugExposure` rows of `hm.event` | [README-SQL-DRUG-EXPOSURE-EVENT.md](README-SQL-DRUG-EXPOSURE-EVENT.md) | `participant_ordinal.sql` run first |
| `src/main/resources/db/parse/release_check_pass_all.sql` | Development only: marks all of a release's checks as passed | [README-SQL-RELEASE-CHECK-PASS-ALL.md](README-SQL-RELEASE-CHECK-PASS-ALL.md) | **the newer `hm` schema** with 11 checks (see below) |

The six readmes above link to each other and to the command readmes (`README-PARSE-*`,
listed [below](#not-needed-now-the-other-commands)). If those aren't copied, the links
that compare a SQL file with its command will be broken. They're context only, so
either copy the `README-PARSE-*` files too or remove those links.

### Which `hm` schema the SQL files need

The target repo's `schema/db/hm_index.sql` creates the tables these files write. This
branch has a newer version than `tislab/dev`'s: it adds `hm.public_summary` and two
release checks. Tested on `tislab/dev`'s `metadata.sql` and `hm_index.sql`, after this
branch's `bootstrap.sql` and a `load` of `src/main/resources/data`:

- **Work with either schema:** `participant_ordinal.sql`, `participant_attribute.sql`,
  `condition_event.sql`, `measurement_observation_event.sql` and
  `drug_exposure_event.sql`.
- **Needs the newer schema:** `release_check_pass_all.sql`. It writes `public_facets` and
  `overview_row`, which `tislab/dev`'s `hm.release_check` rejects. On that schema, remove
  those two from the file's list.
- **`bootstrap.sql`:** works with both. It also creates the `middleware` role and makes
  the `api_*` roles `NOLOGIN`, which the newer schema's `README.md` describes. Anything
  that logs in directly as an `api_*` role stops working after it. See
  [README-bootstrap.md](README-bootstrap.md).

The schema change itself (`schema/db/*.sql`, `*.yaml`, `README.md`) modifies files that
exist in `dev`, so it isn't in the list above. It's described in
[README-SCHEMA-UPDATE-PUBLIC-SUMMARY.md](README-SCHEMA-UPDATE-PUBLIC-SUMMARY.md).

## Edits to existing files

These files exist in `dev`, so they aren't in the lists, but the `load` command needs
these changes to them. All are small.

| File | Change | Why |
|---|---|---|
| `pom.xml` | Remove `<scope>runtime</scope>` from the existing `org.postgresql:postgresql` dependency. Add `org.springframework:spring-jdbc` with `<scope>test</scope>`. | `PostgresConnectionOptions` and `JsonObjectLoadCommand` use the driver's `PGSimpleDataSource` directly. `JsonObjectLoaderPgTest` uses `JdbcTemplate`. (On this branch the driver is declared twice, runtime and compile; one compile-scope entry is enough.) |
| `src/main/java/.../BdcDpCohortBuilderApplication.java` | At the start of `main`: `OptionalInt status = Commands.dispatch(args); if (status.isPresent()) { System.exit(status.getAsInt()); }` | Lets `java -jar app.jar load ...` run the command instead of starting the service. |
| `src/main/java/.../cli/Commands.java` (copied) | Keep only the `load` entry in `COMMANDS`, and remove the imports of the other command classes | The file imports all six commands and won't compile without them. |
| `src/test/java/.../cli/CommandsTest.java` (copied) | Change `containsKeys("load", "setup-db")` to `containsKeys("load")` | It expects `setup-db` to be registered. |
| `README.md` | Optional: the "Load JSON objects into PostgreSQL" and "Fill participant tables with SQL files" sections | Points readers to the readmes. |

Config: no new properties. When a command runs, `Commands` sets `APP_LOG_LEVEL=INFO`
for the log level setting, which `dev` has in `application.properties`
(`logging.level.gov.nih.nhlbi.bdc=${APP_LOG_LEVEL:INFO}`). The comment in `Commands`
calls that file `application.yml`, its name on this branch.

## Optional readmes

| File | Purpose | Needs |
|---|---|---|
| [README-ROLES-DEPLOY-VS-REBUILD.md](README-ROLES-DEPLOY-VS-REBUILD.md) | What `deploy_migrations` and `rebuild_job` are for, from their grants | `bootstrap.sql`; `schema/db/README.md`; `README-bootstrap.md` |
| [README-BASELINE-AGE.md](README-BASELINE-AGE.md) | Write-up of an open issue: the schema's baseline age vs the summary code's index age | Links to files already in `dev` |
| [README-SCHEMA-UPDATE-PUBLIC-SUMMARY.md](README-SCHEMA-UPDATE-PUBLIC-SUMMARY.md) | The `hm.public_summary` schema update, what changed here, what's left | Only useful together with the schema update |
| [README-bootstrap.md](README-bootstrap.md) | Running `bootstrap.sql`, the roles, Azure sign-in, starting over | Listed with the SQL files; its section on the jar's `bootstrap` command doesn't apply without that command |

## Not needed now: the other commands

Their work is done by the SQL files. If they're wanted later, copy each with everything
it needs, and add it back to `Commands.java`.

| File | Purpose | Readme | Needs |
|---|---|---|---|
| `main/db/setup/BootstrapCommand.java` | `bootstrap`: runs `bootstrap.sql` over JDBC, without `psql` | [README-bootstrap.md](README-bootstrap.md#the-jars-bootstrap-command) | `PsqlScript`, `SetupDbCommand.read`, `CliCommand`, `PostgresConnectionOptions`, `db/bootstrap*.sql` |
| `main/db/setup/PsqlScript.java` | Runs the subset of psql (`\set`, `\gexec`, ...) that `bootstrap.sql` uses | | `JsonObjectPathLoader` (connection-failure check) |
| `main/db/setup/SetupDbCommand.java` | `setup-db`: runs the bundled schema scripts | [README-SETUP-DB.md](README-SETUP-DB.md) | `src/main/resources/db/hm_index.sql`, `metadata.sql` |
| `src/main/resources/db/hm_index.sql`, `metadata.sql` | The jar's copies of `schema/db/hm_index.sql` and `metadata.sql`, for `setup-db` | | Must be identical to the target repo's `schema/db/` files (`SetupDbCommandTest` checks). This branch's are the newer schema. |
| `main/db/parse/ReleaseParseCommand.java` | Shared base of the `parse-*` commands: options, transaction, source and target connections | [README-PARSE-PARTICIPANT-ORDINAL.md](README-PARSE-PARTICIPANT-ORDINAL.md#in-the-code) | `CliCommand`, `PostgresConnectionOptions`, `JsonObjectLoader`, `JsonObjectPathLoader` |
| `main/db/parse/ParseParticipantOrdinalCommand.java` | `parse-participant-ordinal` | [README-PARSE-PARTICIPANT-ORDINAL.md](README-PARSE-PARTICIPANT-ORDINAL.md) | `ReleaseParseCommand` |
| `main/db/parse/EventParseCommand.java` | Shared base of the event commands | [README-PARSE-CONDITION-EVENT.md](README-PARSE-CONDITION-EVENT.md#in-the-code) | `ReleaseParseCommand` |
| `main/db/parse/ParseConditionEventCommand.java` | `parse-condition-event` | [README-PARSE-CONDITION-EVENT.md](README-PARSE-CONDITION-EVENT.md) | `EventParseCommand` |
| `main/db/parse/ParseMeasurementObservationEventCommand.java` | `parse-measurement-observation-event` | [README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md](README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md) | `EventParseCommand` |
| `test/db/setup/BootstrapCommandTest.java`, `BootstrapCommandPgTest.java`, `PsqlScriptTest.java` | Tests of `bootstrap` and `PsqlScript` | | The classes above; the Pg test is opt-in (`PG_TEST_BOOTSTRAP`) |
| `test/db/setup/SetupDbCommandTest.java`, `SetupDbCommandPgTest.java` | Tests of `setup-db` | | The Pg test counts the newer schema's tables, functions and indexes, so it fails with `tislab/dev`'s older schema |
| `test/db/parse/Parse*CommandTest.java`, `Parse*CommandPgTest.java` (6 files) | Tests of the `parse-*` commands | | `ParseParticipantOrdinalCommandPgTest` expects the newer schema's 8 partitions per release (7 in `tislab/dev`'s) |
| `readmes/README-SETUP-DB.md`, `README-PARSE-PARTICIPANT-ORDINAL.md`, `README-PARSE-CONDITION-EVENT.md`, `README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md` | The commands' readmes | | Linked from the SQL readmes |

## Not in `dev`, but don't copy

| File | Why it's not in `dev` |
|---|---|
| `backend/data/pg/.gitkeep` | This branch replaced the directory's `.gitignore` with a `.gitkeep`; `dev` keeps its `.gitignore`. Nothing uses the directory's contents. |
| `src/main/resources/application.yml` | `dev` replaced it with `application.properties`. |
| `schema/upstream/summary.yaml`, `schema/summary-validation-pins.json` | Removed in `dev` after this branch started. |
| `src/main/java/.../search/CohortSnapshot.java`, `SearchProbeController.java`, `SearchResponseMapper.java` | Removed in `dev` after this branch started. |
| `src/main/java/.../summary/PageLoadSnapshotService.java`, `summary/graphql/PageLoadSnapshotQueryController.java` | Removed in `dev` after this branch started. |
| `src/main/resources/graphql/core/page-load-snapshot.graphqls`, `search.graphqls` | Removed in `dev` after this branch started. |
| `src/test/java/.../search/SearchProbeGraphQlTest.java`, `summary/PageLoadSnapshotTest.java` | Removed in `dev` after this branch started. |
| `tools/build_harmonized_index.py`, `tools/tests/test_build_harmonized_index.py` | Removed in `dev` after this branch started. |
