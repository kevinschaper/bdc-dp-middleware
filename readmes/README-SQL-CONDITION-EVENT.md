# Filling a release's Condition events in SQL: `condition_event.sql`

[`src/main/resources/db/parse/condition_event.sql`](../src/main/resources/db/parse/condition_event.sql)
fills one release's `Condition` rows of `hm.event` from the `Condition` objects in a
json_object table, entirely in SQL. It's the SQL equivalent of the
[`parse-condition-event`](README-PARSE-CONDITION-EVENT.md) command and writes the same
rows, with the same skips and log lines. It differs in one way: the source table has to
be in the same database as `hm`, usually `bdc_dp_hm_index`.

It's a standalone file. The jar bundles it, but no command runs it.

## Before you run it

- **Ordinals:** fill `hm.participant_ordinal` for the release first, with
  [`participant_ordinal.sql`](README-SQL-PARTICIPANT-ORDINAL.md) or the
  `parse-participant-ordinal` command. Each event's `ordinal` is its participant's
  ordinal there. If the release has none, the file stops and writes nothing.
- **The source table:** `load` has put the release's objects in a json_object table in
  the same database. The user running the file needs to read it; for `rebuild_job`:

  ```sql
  GRANT USAGE ON SCHEMA dp_data TO rebuild_job;
  GRANT SELECT ON dp_data.json_object TO rebuild_job;
  ```

- **Permissions on `hm`:** `rebuild_job` already has what it needs: `INSERT`/`DELETE` on
  `hm.event` and `EXECUTE` on `hm.create_release_partitions`.

## Running it

| Setting | Default | Meaning |
|---|---|---|
| `parse.release` | *(required)* | The release |
| `parse.source_schema` | `dp_data` | Schema of the json_object table |
| `parse.source_table` | `json_object` | The json_object table |

```bash
psql -v ON_ERROR_STOP=1 -h HOST -d bdc_dp_hm_index -U rebuild_job \
     -c "SET parse.release = '2026.10'" \
     -f src/main/resources/db/parse/condition_event.sql
```

In pgAdmin's Query Tool, run the `SET` and then the file. Settings last for the session,
so set `parse.release` again before each run.

## What it does

One `DO` block, so it's all or nothing:

1. Checks `parse.release`.
2. Calls `hm.create_release_partitions(release)`.
3. Stops if the release has no rows in `hm.participant_ordinal`. Since the block is one
   statement, the partitions from step 2 are rolled back too.
4. Deletes the release's `Condition` rows from `hm.event`. Other classes' rows
   (`MeasurementObservation`, ...) and other releases stay.
5. Runs one `WITH ... INSERT ... SELECT`. It:
   - reads each distinct `Condition` object and works out its first problem, if any;
   - inserts the records that have none;
   - returns the log lines from the same pass.
6. Prints the log lines and a summary.

### Matching the ordinals

`hm.event` has no participant id column. Each record's `associated_participant` is
joined to the release's `hm.participant_ordinal.participant_id`, and the row takes that
participant's `ordinal`. The join uses the table's unique `(release, participant_id)`
index. A record whose participant isn't in the release, or that has no
`associated_participant`, is skipped and counted.

The id is matched exactly, as the command matches it. `participant_ordinal.sql` trims
participant ids, so an `associated_participant` of `" P3"` doesn't match `P3` and the
record is skipped.

## Mapping

Per `ConditionEvent` in [`schema/db/hm_index.yaml`](../schema/db/hm_index.yaml). Values
are copied as they are, without recoding.

| `hm.event` column | value |
|---|---|
| `release` | `parse.release` |
| `source_record_id` | `id` |
| `source_class` | `Condition` |
| `source_file` | the file the object was loaded from, without its directories (`/` or `\`) |
| `record_provenance` | `condition_provenance` |
| `ordinal` | `associated_participant`'s ordinal in `hm.participant_ordinal` for the release |
| `visit_id` | `associated_visit` |
| `age_start_days` | `age_at_condition_start` |
| `age_end_days` | `age_at_condition_end` |
| `age_start_slot` | `age_at_condition_start`, always |
| `concept` | `condition_concept`, or `N/A` when missing |
| `status` | `condition_status` (`ABSENT` records are kept) |
| `relationship` | `relationship_to_participant`, or `N/A` when missing |
| `value_numeric`, `value_operator`, `unit` | NULL: they don't apply to conditions |

- **Missing values:** a value that's missing, JSON `null` or blank counts as missing.
- **Untrimmed text:** other values are copied untrimmed, the way the command copies them.
  A number or boolean is written as its text, e.g. `12` or `true`.
- **Ages:** ages must be whole numbers of days, so `22410` and `22410.0` both become
  22410. Negative ages are copied as they are.
- **Enums:** values aren't checked against the enums. A `condition_status` or
  `relationship_to_participant` outside its enum is written as it is.
- **Copies:** the same object loaded from several files is written once, with the first
  file in byte order. Since `load` keys rows by `(study, type, id)`, copies come from different studies.

## Problems

Each problem is reported with its count and up to five example ids in byte order. A
record is counted under its first problem only, checked in this order:

| Case | What happens |
|---|---|
| `parse.release` not set | error: `parse.release is not set: SET parse.release = 'RELEASE' first` |
| invalid release name | error: `invalid release name: ...` |
| the release has no participant ordinals | error: `Stopped, nothing was written: ...; run participant_ordinal.sql first` |
| the same id with different content in different files | every copy skipped (WARNING) |
| an object or list where one value belongs | skipped: `with a bad FIELD (not a single value)` |
| an age that isn't a number (`"12"`), not whole (`1.5`), or outside `integer` range | skipped: `with a bad FIELD (not a number / not a whole number / out of range)` |
| no `associated_participant`, or one not in the release's `hm.participant_ordinal` | skipped: `with no participant_ordinal for associated_participant in this release` |
| `condition_concept` or `relationship_to_participant` missing | written as `N/A`, counted (NOTICE) |

Skipped records don't stop the file; the other records are written.

## Output

```
NOTICE:  Condition records 1 with no condition_concept (written as N/A) (e.g. e_noconcept)
WARNING:  Skipped Condition records 3 with no participant_ordinal for associated_participant in this release (e.g. e_nopart, e_unknownpart, e_ws_part)
NOTICE:  Filled release 2026.10 of hm.event (Condition) from dp_data."json_object": 50007 Condition events written, 10 records skipped (0 rows replaced)
```

The quotes around `json_object` are harmless: it's a keyword in PostgreSQL 16.

## Performance

All the work happens on the server, in one statement:

- **De-duplicating:** the server groups every `Condition` object by id and content to
  find copies and conflicts. Large releases use disk when this exceeds `work_mem`, and a
  `temp_file_limit` lower than that makes the file fail.
- **Ordinal lookups:** one hash join against the release's participants.
- **Writes:** the delete and the insert are one transaction. The old rows stay readable
  until it commits, the deleted rows are dead space until autovacuum, and `hm.event`'s
  primary key and three indexes are kept up to date during the insert.

## Compared with the `parse-condition-event` command

| | SQL file | command |
|---|---|---|
| source table | same database as `hm` | any database (`--source.db.*`) |
| how rows are written | `INSERT ... SELECT` on the server | streamed with `COPY`, ordinals looked up in batches |
| results | same rows | same rows |
| messages | same counts and examples, as NOTICE/WARNING | as INFO/WARN log lines |
| exit status | psql's (3 for a script error with `ON_ERROR_STOP`) | 0, 1 or 2 |

## How it was tested

There's no automated test. It was checked by hand on a disposable PostgreSQL 16, after
`bootstrap.sql`, `hm_index.sql` and `participant_ordinal.sql`, as `rebuild_job`.

- **The data:** a source with 20,000 participants and 50,000 generated Conditions, plus
  19 edge-case records:
  - copies in two files, one of them with a `\` path;
  - conflicting copies;
  - a blank concept and a missing relationship;
  - object and list values;
  - ages `22410.0`, `1.5`, `"12"`, `-5` and 30,000,000,000;
  - missing, unknown and space-padded participants;
  - a numeric concept and a boolean status.
- **Against the command:** the file wrote 50,007 rows and skipped 10. Then
  `parse-condition-event` ran on the same release. Both reported the same counts and
  examples, and `EXCEPT ALL` found no row in one result that wasn't in the other.
- **Ordinals:** every event's ordinal equaled its `associated_participant`'s in
  `hm.participant_ordinal`.
- **Re-run:** it replaced the 50,007 Condition rows and kept a `MeasurementObservation`
  row.
- **Errors:** without `parse.release`, and for a release with no ordinals, it stopped
  with the errors above. In the second case, it left no partitions behind.
