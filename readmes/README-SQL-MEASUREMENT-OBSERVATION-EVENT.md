# Filling a release's MeasurementObservation events in SQL: `measurement_observation_event.sql`

[`src/main/resources/db/parse/measurement_observation_event.sql`](../src/main/resources/db/parse/measurement_observation_event.sql)
fills one release's `MeasurementObservation` rows of `hm.event` from the
`MeasurementObservation` objects in a json_object table, entirely in SQL. It's the SQL
equivalent of the
[`parse-measurement-observation-event`](README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md)
command and writes the same rows, with the same skips and log lines. It differs in one
way: the source table has to be in the same database as `hm`, usually `bdc_dp_hm_index`.

It's built like [`condition_event.sql`](README-SQL-CONDITION-EVENT.md) and runs the same
way. It's a standalone file. The jar bundles it, but no command runs it.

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
     -f src/main/resources/db/parse/measurement_observation_event.sql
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
4. Deletes the release's `MeasurementObservation` rows from `hm.event`. Other classes'
   rows (`Condition`, ...) and other releases stay.
5. Runs one `WITH ... INSERT ... SELECT`. It:
   - reads each distinct `MeasurementObservation` object and works out its first
     problem, if any;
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

Per `MeasurementObservationEvent` in [`schema/db/hm_index.yaml`](../schema/db/hm_index.yaml).
Values are copied as they are, without recoding.

| `hm.event` column | value |
|---|---|
| `release` | `parse.release` |
| `source_record_id` | `id` |
| `source_class` | `MeasurementObservation` |
| `source_file` | the file the object was loaded from, without its directories (`/` or `\`) |
| `ordinal` | `associated_participant`'s ordinal in `hm.participant_ordinal` for the release |
| `visit_id` | `associated_visit` |
| `age_start_days` | `age_at_observation` |
| `age_start_slot` | `age_at_observation`, always |
| `concept` | `observation_type`, or `N/A` when missing |
| `value_numeric` | `value_quantity.value_decimal`, else `value_quantity.value_integer` |
| `value_operator` | `value_quantity.operator`, as written (e.g. `<`, not `LESS_THAN`) |
| `unit` | `value_quantity.unit`, as written |
| `record_provenance`, `age_end_days`, `status`, `relationship` | NULL: MeasurementObservation has no such slots |

- **Missing values:** a value that's missing, JSON `null` or blank counts as missing.
- **Untrimmed text:** other text is copied untrimmed, the way the command copies it.
- **Non-numeric values:** an observation whose value isn't a number is still written,
  with `value_numeric` NULL. That covers no `value_quantity`, a `value_quantity` with
  only `value_concept`, and `value_string`, `value_boolean` or `value_enum`, none of
  which has a column. `method_type`, `qualifier`, `associated_assay` and
  `value_quantity.id` have no column either.
- **Exact numbers:** numbers are kept exactly, as PostgreSQL `numeric`. A `value_decimal`
  of `5.40` is stored as `5.40`, and a 30-digit decimal keeps all its digits.
- **`value_integer`:** it must be a whole number, but `7.0` counts as one and is
  stored as `7.0`.
- **`value_decimal` and `value_integer` both set:** if they differ, `value_decimal` is
  written and the record is counted in a NOTICE. The `quantity_value_conflict` release
  check covers this too. Equal values (`5.0` and `5`) aren't counted.
- **Ages:** ages must be whole numbers of days, so `24090.0` is written as 24090.
- **No recoding or checks:** operators aren't converted to enum names and units aren't
  normalized. The `unit_inconsistent` release check covers units after UCUM
  normalization.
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
| `associated_visit` an object or list | skipped: `with a bad associated_visit (not a single value)` |
| `age_at_observation` not a number (`"5"`), not whole (`1.5`), or outside `integer` range | skipped: `with a bad age_at_observation (...)` |
| `observation_type` an object or list | skipped |
| `value_quantity` not an object (e.g. a list) | skipped: `with a bad value_quantity (not an object)` |
| `value_decimal` or `value_integer` not a number, or `value_integer` not whole | skipped: `with a bad value_quantity.value_... (...)` |
| `operator` or `unit` an object or list | skipped |
| `associated_participant` an object or list | skipped |
| no `associated_participant`, or one not in the release's `hm.participant_ordinal` | skipped: `with no participant_ordinal for associated_participant in this release` |
| `observation_type` missing | written as `N/A`, counted (NOTICE) |
| `value_decimal` and `value_integer` differ | `value_decimal` written, counted (NOTICE) |

Skipped records don't stop the file; the other records are written.

## Output

```
NOTICE:  MeasurementObservation records 1 with no observation_type (written as N/A) (e.g. e_notype)
NOTICE:  MeasurementObservation records 1 with value_quantity.value_decimal and value_integer different (value_decimal written) (e.g. e_differ)
WARNING:  Skipped MeasurementObservation records 1 with a bad value_quantity (not an object) (e.g. e_q_array)
WARNING:  Skipped MeasurementObservation records 3 with no participant_ordinal for associated_participant in this release (e.g. e_nopart, e_unknownpart, e_ws_part)
NOTICE:  Filled release 2026.10 of hm.event (MeasurementObservation) from dp_data."json_object": 50009 MeasurementObservation events written, 15 records skipped (0 rows replaced)
```

## Performance

The same as [`condition_event.sql`'s](README-SQL-CONDITION-EVENT.md#performance), all
on the server in one statement:

- **De-duplicating:** grouping the objects by id and content to find copies and
  conflicts can spill to disk for large releases. A low `temp_file_limit` makes it fail.
- **Ordinal lookups:** one hash join against the release's participants.
- **Writes:** the delete and the insert happen in one transaction, maintaining
  `hm.event`'s primary key and three indexes.

## Compared with the `parse-measurement-observation-event` command

| | SQL file | command |
|---|---|---|
| source table | same database as `hm` | any database (`--source.db.*`) |
| how rows are written | `INSERT ... SELECT` on the server | streamed with `COPY`, ordinals looked up in batches |
| results | same rows, same exact numbers | same rows, same exact numbers |
| messages | same counts and examples, as NOTICE/WARNING | as INFO/WARN log lines |
| exit status | psql's (3 for a script error with `ON_ERROR_STOP`) | 0, 1 or 2 |

## How it was tested

There's no automated test. It was checked by hand on a disposable PostgreSQL 16, after
`bootstrap.sql`, `hm_index.sql`, `participant_ordinal.sql` and `condition_event.sql`, as
`rebuild_job`.

- **The data:** a source with 20,000 participants and 50,000 generated observations,
  with decimal, integer, operator, concept-only and missing quantities. It also had 26
  edge-case records:
  - copies in two files, one of them with a `\` path;
  - conflicting copies;
  - a blank type;
  - differing and equal decimal and integer values;
  - `value_integer` `7.0` and `7.5`, and a string `value_decimal`;
  - a list `value_quantity` and a null one;
  - a 39-digit decimal;
  - an object unit and a list operator;
  - padded text;
  - ages `1.5`, `24090.0`, `"5"` and 30,000,000,000;
  - a bad visit and a bad type;
  - missing, unknown, padded and object participants.
- **Against the command:** the file wrote 50,009 rows and skipped 15. Then
  `parse-measurement-observation-event` ran on the same release. Both reported the same
  counts and examples, and `EXCEPT ALL` found no row in one result that wasn't in the
  other. `value_numeric` also had the same text in both, so `5.40` and `7.0` kept their
  scale.
- **Other classes:** the release's `Condition` row from `condition_event.sql` was
  kept.
- **Errors:** without `parse.release`, and for a release with no ordinals, it stopped
  with the errors above. In the second case, it left no partitions behind.
