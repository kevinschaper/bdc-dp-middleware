# Filling a release's Condition events

The service jar has a `parse-condition-event` command. It fills one release's `Condition`
rows of `hm.event` in `bdc_dp_hm_index` from the `Condition` objects that the
[`load`](README-LOAD.md) command stored in a json_object table. It's a parse-x command
like [`parse-participant-ordinal`](README-PARSE-PARTICIPANT-ORDINAL.md), and takes the
same options.

Run `parse-participant-ordinal` for the release first: each event's `ordinal` is its
participant's in `hm.participant_ordinal`.

## Columns

Per `ConditionEvent` in `schema/db/hm_index.yaml`. Values are copied as they are,
without recoding.

| `hm.event` column | value |
|---|---|
| `release` | the `RELEASE` argument |
| `source_record_id` | `id` |
| `source_class` | `Condition` |
| `source_file` | the name of the file the object was loaded from, without its directories |
| `record_provenance` | `condition_provenance` |
| `ordinal` | the `hm.participant_ordinal` ordinal of `associated_participant`, in the same release |
| `visit_id` | `associated_visit` |
| `age_start_days` | `age_at_condition_start` |
| `age_end_days` | `age_at_condition_end` |
| `age_start_slot` | `age_at_condition_start`, always (the slot `age_start_days` comes from) |
| `concept` | `condition_concept`, or `N/A` when missing |
| `status` | `condition_status` (`ABSENT` records are kept) |
| `relationship` | `relationship_to_participant`, or `N/A` when missing |
| `value_numeric`, `value_operator`, `unit` | NULL: they don't apply to conditions |

`associated_evidence` has no column. A value that's null or blank counts as missing.

Values aren't checked against the schema's enums. A `condition_status` or
`relationship_to_participant` outside `HistoricalStatusEnum` or `FamilyRelationshipEnum`
is written as it is. Ages are read exactly, and must be whole numbers of days: `22410`
and `22410.0` are both written as 22410.

## What the command does

1. In one transaction on `bdc_dp_hm_index`, it calls `hm.create_release_partitions(RELEASE)`,
   which creates the release's partitions that don't exist yet.
2. It checks that the release has participant ordinals. If there are none, it stops and
   changes nothing: run `parse-participant-ordinal` first.
3. It deletes the release's `Condition` rows from `hm.event`. Other classes' rows
   (Procedure, DrugExposure, ...) and other releases stay.
4. It streams the `Condition` objects from the source, in one read-only snapshot, and
   copies their rows in with `COPY`. Then it commits; a failure rolls it all back.

### Memory

Memory doesn't grow with the number of participants or Conditions. The source is read
through a cursor, 10,000 rows at a time, and the rows go to the target with `COPY` in
small chunks. Ordinals are looked up 10,000 Conditions at a time: one query per batch,
`participant_id = ANY (...)` on `hm.participant_ordinal`'s unique
`(release, participant_id)` index, on a second connection to the target, since the first
one is busy with the `COPY`. Release 2026.10 with 2M participants and 4M Conditions ran
in 84 s with `-Xmx64m`.

The work that grows with the data happens on the database servers:

- **Source:** the source server sorts every `Condition` object by id, in byte order, to
  find the same id in several files. That order can't use the table's index, so for
  large releases the sort uses disk (temp files), and a server `temp_file_limit` lower
  than it makes the command fail.
- **Target:** the delete and the copy are one transaction, so the release's old rows
  stay readable until it commits. That costs WAL in proportion to the rows, leaves the
  deleted rows as dead space until autovacuum, and keeps `hm.event`'s primary key and 3
  indexes up to date row by row during the `COPY`.

### Missing and bad values

| case | what happens |
|---|---|
| `condition_concept` or `relationship_to_participant` missing | written as `N/A`, counted in the log (INFO) |
| any other value missing | NULL |
| `associated_participant` missing, or not in `hm.participant_ordinal` for the release | record skipped, logged (WARN) |
| an age present but not a whole number (`1.5`, `"12"`) or out of `integer` range | record skipped, logged |
| an object or list where one value belongs | record skipped, logged |
| the same id loaded from several files with different content | record skipped (every copy), logged |
| the same id loaded from several files with the same content | written once, with the first file name in byte order |

Each log line gives the count and up to five example ids. Skipped records don't change
the exit status. A record is counted under its first problem only.

## Usage

```
java -jar target/app.jar parse-condition-event --source.db.name=DATABASE [OPTIONS] RELEASE
java -jar target/app.jar parse-condition-event --help
```

```bash
PGPASSWORD='rebuild_job password' java -jar target/app.jar parse-condition-event \
    --source.db.name=dp_source --source.db.user=me --source.db.password='my password' 2026.10
```

The `RELEASE` rules and the options are the same as
[parse-participant-ordinal's](README-PARSE-PARTICIPANT-ORDINAL.md#usage): the target
`--db.*` (default `bdc_dp_hm_index` as `rebuild_job`), the source `--source.db.*`
(`--source.db.name` required, the rest falling back to the target's), and
`--source.schema` / `--source.table` (default `dp_data.json_object`). It has no options of
its own.

## Output

```
INFO  ... Filling release 2026.10 of hm.event (Condition) in database bdc_dp_hm_index on localhost:5432 as rebuild_job, from "dp_data"."json_object" in database dp_source on localhost:5432 as me
INFO  ... Condition records 1 with no condition_concept (written as N/A) (e.g. c2)
WARN  ... Skipped Condition records 2 with no participant_ordinal for associated_participant in this release (e.g. c7, c9)
INFO  ... Filled release 2026.10 of hm.event (Condition): 4998 Condition events written, 2 records skipped (5000 rows replaced)
```

### Exit status

| status | meaning |
|---|---|
| `0` | the rows were written (some records may have been skipped: see the log) |
| `1` | the release has no participant ordinals, or a statement failed; nothing was changed |
| `2` | usage error, PostgreSQL unavailable (including a wrong password), or a database is missing |

For other errors, see [parse-participant-ordinal's troubleshooting](README-PARSE-PARTICIPANT-ORDINAL.md#troubleshooting).

## In the code

The command is `db.parse.ParseConditionEventCommand`. It only maps a Condition object to
its row: the columns above, and which of them get `N/A`. Everything else is shared by the
event commands in `db.parse.EventParseCommand`: the steps above, the batched ordinal
lookup, the duplicate ids, the `N/A` and skip counts, and replacing only the command's
own `source_class`. Below that is `db.parse.ReleaseParseCommand`, shared by every parse-x
command (see [parse-participant-ordinal](README-PARSE-PARTICIPANT-ORDINAL.md#in-the-code)).

## Running the PostgreSQL tests

`ParseConditionEventCommandPgTest` uses the same opt-in and setup as
`ParseParticipantOrdinalCommandPgTest`; use a disposable server:

```bash
PG_TEST_BOOTSTRAP=true PG_TEST_DB=postgres PG_TEST_USER=postgres PG_TEST_PASSWORD='...' ./mvnw test
```

`ParseConditionEventCommandTest` checks the column mapping and needs no database.
