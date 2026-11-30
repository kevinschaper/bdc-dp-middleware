# Numbering a release's participants

The service jar has a `parse-participant-ordinal` command. It fills one release's
partition of `hm.participant_ordinal` in `bdc_dp_hm_index` with the `Participant` objects
that the [`load`](README-LOAD.md) command stored in a json_object table:

| column | value |
|---|---|
| `release` | the `RELEASE` argument |
| `ordinal` | 1, 2, 3, ... in order of consent group, then study, then participant id |
| `participant_id` | the object's `id` |
| `research_study_id` | `member_of_research_study` |
| `consent_group` | `consent_group_id`, or `--parse.default-consent-group` when it's missing |

Each consent group's ordinals are contiguous, as `hm.group_range` expects. The ids are
compared byte by byte (`COLLATE "C"`), so the same data always gets the same numbers,
whatever the server's collation.

## Quick start

```bash
# After bootstrap and setup-db (readmes/README-SETUP-DB.md), load the Participant files somewhere
java -jar target/app.jar load --db.name=dp_source --db.user=me src/main/resources/data

# Number them as release 2026.10, as rebuild_job
PGPASSWORD='rebuild_job password' java -jar target/app.jar parse-participant-ordinal \
    --source.db.name=dp_source --source.db.user=me --source.db.password='my password' 2026.10
```

The sample data has no `consent_group_id`, so for it add
`--parse.default-consent-group=phs000000.c1` (or another value).

## What the command does

1. **Checks the source**, in one snapshot. A row of type `Participant` is one
   participant; the same object loaded from several files counts once. The command
   stops, and writes nothing, when any participant has no `member_of_research_study`,
   has no `consent_group_id` (and there's no default), or has a different study or
   consent group in different objects with the same id. The log lists how many of each
   and up to five ids. Blank values count as missing.
2. **In one transaction on `bdc_dp_hm_index`**:
   - calls `hm.create_release_partitions(RELEASE)`, which creates the release's
     partitions of every `hm` table that don't exist yet;
   - deletes the release's rows from `hm.participant_ordinal`;
   - copies the numbered participants in (with `COPY`, streamed from the source).

   Then it commits. A failure rolls all of it back, so the old rows stay. Other
   releases' rows are never touched. Running it again replaces the release's rows,
   and on the same data gives the same rows.

It doesn't fill `hm.group_range` or any other `hm` table, and doesn't check that the
release exists in `bdc_dp_metadata.catalog.release`.

The event commands, [`parse-condition-event`](README-PARSE-CONDITION-EVENT.md) and
[`parse-measurement-observation-event`](README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md),
look up each record's ordinal here, so run this command for a release before them.

### Memory and database load

The command's memory doesn't grow with the number of participants:

- **Checks:** the check in step 1 is one aggregate query on the source server, which
  returns only counts and example ids.
- **Reading:** the participants are read through a cursor, 10,000 rows at a time.
- **Writing:** they're streamed to the target with `COPY` in 64 KB chunks.

With 2M participants it ran in 15 s with `-Xmx64m`.

The work that grows with the data happens on the database servers:

- **Source:** the source is read twice: once for the check, once for the copy. Both
  passes deduplicate and sort every Participant object by consent group, study and id
  in byte order. That order can't use the table's index, so for large releases
  PostgreSQL sorts on disk (temp files). A server `temp_file_limit` lower than that sort
  makes the command fail.
- **Target:** the delete and the copy are one transaction, so the release's old rows
  stay readable until it commits. That costs WAL in proportion to the rows, leaves the
  deleted rows as dead space until autovacuum, and keeps the table's indexes up to date
  row by row during the `COPY`.

## Usage

```
java -jar target/app.jar parse-participant-ordinal --source.db.name=DATABASE [OPTIONS] RELEASE
java -jar target/app.jar parse-participant-ordinal --help
```

`RELEASE` is letters, digits, `.`, `_` and `-`, up to 31 characters, starting with a
letter or digit (what `hm.release_suffix` accepts). The partitions are named after it:
release `2026.10` is in `hm.participant_ordinal_r2026_10`.

### Target connection

The same options as `load`, `bootstrap` and `setup-db`, with defaults for the name and
user.

| option | default | meaning |
|---|---|---|
| `--db.name=DATABASE` | `bdc_dp_hm_index` | database with `hm.participant_ordinal` |
| `--db.user=USER` | `rebuild_job` | user to connect as |
| `--db.password=PASSWORD` | `PGPASSWORD`, else none | its password |
| `--db.host=HOST` | `localhost` | |
| `--db.port=PORT` | `PGPORT`, else `5432` | |

`rebuild_job` is the role `hm_index.sql` grants this to: it can run
`hm.create_release_partitions` and write the `hm` tables.

### Source connection

| option | default | meaning |
|---|---|---|
| `--source.db.name=DATABASE` | *(required)* | database the Participant objects were loaded into |
| `--source.db.user=USER` | `--db.user` | |
| `--source.db.password=PASSWORD` | the target's password | |
| `--source.db.host=HOST` | `--db.host` | |
| `--source.db.port=PORT` | `--db.port` | |
| `--source.schema=NAME` | `dp_data` | the table's schema, as `load`'s `--load.schema` |
| `--source.table=NAME` | `json_object` | the table, as `load`'s `--load.table` |

The source user needs `USAGE` on the schema and `SELECT` on the table. The command only
reads from the source.

### Options

| option | default | meaning |
|---|---|---|
| `--parse.default-consent-group=ID` | none: a missing one is an error | consent group for participants without a `consent_group_id` |
| `--logging.level.gov.nih.nhlbi.bdc=LEVEL` | `INFO` | |

## Output

```
INFO ... ParseParticipantOrdinalCommand : Filling release 2026.10 of hm.participant_ordinal in database bdc_dp_hm_index on localhost:5432 as rebuild_job, from "dp_data"."json_object" in database dp_source on localhost:5432 as me
INFO ... ParseParticipantOrdinalCommand : Filled release 2026.10 of hm.participant_ordinal: 1000 participants, ordinals 1 to 1000 (0 rows replaced)
```

```
ERROR ... ParseParticipantOrdinalCommand : Stopped, nothing was written: 1000 participants with no consent_group_id (e.g. 00106202-..., ...); give --parse.default-consent-group=ID to use ID for those without one
```

### Exit status

| status | meaning |
|---|---|
| `0` | the partition was filled |
| `1` | the source data has problems, or a statement failed (e.g. a missing source table or `hm` schema); nothing was changed |
| `2` | usage error (no or several releases, a bad release name, no `--source.db.name`, a bad number), PostgreSQL unavailable (including a wrong password), or a database is missing |

## Troubleshooting

| message | cause / fix |
|---|---|
| `missing --source.db.name` | Name the database `load` wrote to. |
| `invalid release name` | See [Usage](#usage). |
| `participants with no consent_group_id` | The Participant objects have no consent group. Add it to the data, or pass `--parse.default-consent-group`. |
| `participants with no member_of_research_study` | Fix the data. |
| `different studies or consent groups in different objects with the same id` | The same participant id was loaded from files that disagree. Fix or remove one of the files, and reload. |
| `relation "dp_data.json_object" does not exist` | Wrong `--source.db.name`, `--source.schema` or `--source.table`, or nothing was loaded. |
| `function hm.create_release_partitions(...) does not exist` / `schema "hm" does not exist` | Run `setup-db` first. |
| `permission denied ...` | The target user isn't `rebuild_job` (or the owner), or the source user can't read the table. |
| `password authentication failed for user "rebuild_job"` | Login roles have no password until one is set. As the administrator: `\password rebuild_job`. |

## In the code

The command is `db.parse.ParseParticipantOrdinalCommand`. What every parse-x command
shares is in `db.parse.ReleaseParseCommand`:

- the `RELEASE` argument and its check;
- the target and source options;
- the read-only source snapshot;
- the one target transaction, starting with `hm.create_release_partitions`;
- streaming with `COPY`;
- the problem counts in the log;
- the exit status.

## Running the PostgreSQL tests

`ParseParticipantOrdinalCommandPgTest` runs `bootstrap --bootstrap.clean` and `setup-db hm`
before each test, then the command as `rebuild_job`. Its source table is in a throwaway
schema of `PG_TEST_DB`. It uses the same opt-in as the other destructive tests; use a
disposable server:

```bash
PG_TEST_BOOTSTRAP=true PG_TEST_DB=postgres PG_TEST_USER=postgres PG_TEST_PASSWORD='...' ./mvnw test
```

`ParseParticipantOrdinalCommandTest` needs no database.
