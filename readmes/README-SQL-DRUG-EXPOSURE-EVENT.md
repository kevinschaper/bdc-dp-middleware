# Filling a release's DrugExposure events in SQL: `drug_exposure_event.sql`

[`src/main/resources/db/parse/drug_exposure_event.sql`](../src/main/resources/db/parse/drug_exposure_event.sql)
fills one release's `DrugExposure` rows of `hm.event` from the `DrugExposure` objects in
a json_object table, entirely in SQL. The source table has to be in the same database as
`hm`, usually `bdc_dp_hm_index`.

There's no `parse-drug-exposure-event` command. The file follows the same rules as
[`condition_event.sql`](README-SQL-CONDITION-EVENT.md) and the Java event commands. A
DrugExposure is read the way a Condition is, with its own fields and without a
relationship. It's a standalone file. The jar bundles it, but no command runs it.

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
     -f src/main/resources/db/parse/drug_exposure_event.sql
```

In pgAdmin's Query Tool, run the `SET` and then the file, or uncomment and edit the
`SET` line near the top of the file. Settings last for the session, so set
`parse.release` again before each run.

## What it does

One `DO` block, so it's all or nothing:

1. Checks `parse.release`.
2. Calls `hm.create_release_partitions(release)`.
3. Stops if the release has no rows in `hm.participant_ordinal`. Since the block is one
   statement, the partitions from step 2 are rolled back too.
4. Deletes the release's `DrugExposure` rows from `hm.event`. Other classes' rows
   (`Condition`, `MeasurementObservation`, ...) and other releases stay.
5. Runs one `WITH ... INSERT ... SELECT`. It:
   - reads each distinct `DrugExposure` object and works out its first problem, if any;
   - inserts the records that have none;
   - returns the log lines from the same pass.
6. Prints the log lines and a summary.

### Matching the ordinals

`hm.event` has no participant id column. Each record's `associated_participant` is
joined to the release's `hm.participant_ordinal.participant_id`, and the row takes that
participant's `ordinal`. The join uses the table's unique `(release, participant_id)`
index. A record whose participant isn't in the release, or that has no
`associated_participant`, is skipped and counted.

The id is matched exactly, as the event commands match it. `participant_ordinal.sql`
trims participant ids, so an `associated_participant` of `" P3"` doesn't match `P3` and
the record is skipped.

## Mapping

Per `DrugExposureEvent` in [`schema/db/hm_index.yaml`](../schema/db/hm_index.yaml).
`DrugExposure` and its parent `Exposure` are in the pinned BDC-HM
([`synthetic/bdchm.yaml`](../synthetic/bdchm.yaml)). Values are copied as they are,
without recoding.

| `hm.event` column | value |
|---|---|
| `release` | `parse.release` |
| `source_record_id` | `id` |
| `source_class` | `DrugExposure` |
| `source_file` | the file the object was loaded from, without its directories (`/` or `\`) |
| `record_provenance` | `exposure_provenance` |
| `ordinal` | `associated_participant`'s ordinal in `hm.participant_ordinal` for the release |
| `visit_id` | `associated_visit` |
| `age_start_days` | `age_at_exposure_start` |
| `age_end_days` | `age_at_exposure_end` |
| `age_start_slot` | `age_at_exposure_start`, always |
| `concept` | `drug_concept`, or `N/A` when missing |
| `status` | `exposure_status` (`ABSENT` records are kept) |
| `relationship`, `value_numeric`, `value_operator`, `unit` | NULL: DrugExposure has no such slots |

- **Not stored:** `refills`, `quantity`, `days_supply`, `sig` and `route_concept` have
  no column in `hm.event`.
- **`concept` is required in `hm.event`:** a missing `drug_concept` is written as `N/A`
  and counted, as the event commands do for required columns.
- **The end age isn't filled in:** BDC-HM says `age_at_exposure_end` equals the start
  age when there's no end date. The file still leaves `age_end_days` NULL when the end
  age is missing, because `hm.event` never imputes times (the `Event` class in
  `hm_index.yaml`).
- **Missing values:** a value that's missing, JSON `null` or blank counts as missing.
- **Untrimmed text:** other values are copied untrimmed. A number or boolean is written
  as its text, e.g. `12` or `true`.
- **Ages:** ages must be whole numbers of days, so `22410.0` becomes 22410.
- **Enums:** values aren't checked against their enums (`DrugExposureConceptEnum`,
  `HistoricalStatusEnum`, `DrugExposureProvenanceEnum`).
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
| `exposure_provenance` or `associated_visit` an object or list | skipped: `with a bad FIELD (not a single value)` |
| an age that isn't a number (`"12"`), not whole (`1.5`), or outside `integer` range | skipped: `with a bad age_at_exposure_start/end (...)` |
| `drug_concept`, `exposure_status` or `associated_participant` an object or list | skipped |
| no `associated_participant`, or one not in the release's `hm.participant_ordinal` | skipped: `with no participant_ordinal for associated_participant in this release` |
| `drug_concept` missing | written as `N/A`, counted (NOTICE) |

Skipped records don't stop the file; the other records are written.

## Output

```
NOTICE:  DrugExposure records 2 with no drug_concept (written as N/A) (e.g. e_noconcept, e_nullconcept)
WARNING:  Skipped DrugExposure records 3 with no participant_ordinal for associated_participant in this release (e.g. e_nopart, e_unknownpart, e_ws_part)
NOTICE:  Filled release 2026.10 of hm.event (DrugExposure) from dp_data."json_object": 50007 DrugExposure events written, 13 records skipped (0 rows replaced)
```

## Performance

The same as [`condition_event.sql`'s](README-SQL-CONDITION-EVENT.md#performance), all
on the server in one statement:

- **De-duplicating:** grouping the objects by id and content to find copies and
  conflicts can spill to disk for large releases. A low `temp_file_limit` makes it fail.
- **Ordinal lookups:** one hash join against the release's participants.
- **Writes:** the delete and the insert happen in one transaction, maintaining
  `hm.event`'s primary key and three indexes.

## How it was tested

There's no automated test. It was checked by hand on a disposable PostgreSQL 16, after
`bootstrap.sql`, `hm_index.sql`, `participant_ordinal.sql`, `condition_event.sql` and
`measurement_observation_event.sql`, as `rebuild_job`.

- **The data:** a source with 20,000 participants and 50,000 generated DrugExposures,
  with `quantity`, `refills`, `days_supply`, `sig` and `route_concept` too. It also had
  22 edge-case records:
  - copies in two files, one of them with a `\` path;
  - conflicting copies;
  - a blank concept and a null concept;
  - object and list values in each field;
  - start ages `22410.0`, `1.5` and `"12"`, and end ages `2.5` and 30,000,000,000;
  - a start age without an end age;
  - missing, unknown, padded and list participants;
  - a numeric concept and a boolean status.
- **Against an independent reference:** there's no DrugExposure command, so every
  DrugExposure object was copied as a Condition, with its fields renamed
  (`drug_concept` to `condition_concept`, and so on). The Java `parse-condition-event`
  command ran on the copies for a second release. Both wrote 50,007 rows and skipped 13,
  with the same counts and examples per problem. `EXCEPT ALL` over every column except
  the class, slot name and relationship found no differences.
- **Ordinals:** every event's ordinal equaled its `associated_participant`'s in
  `hm.participant_ordinal`.
- **Re-run:** it replaced the 50,007 DrugExposure rows and kept the release's
  `Condition` and `MeasurementObservation` rows.
- **Errors:** without `parse.release`, and for a release with no ordinals, it stopped
  with the errors above. In the second case, it left no partitions behind.
