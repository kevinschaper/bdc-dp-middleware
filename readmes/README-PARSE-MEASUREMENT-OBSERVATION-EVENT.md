# Filling a release's MeasurementObservation events

The service jar has a `parse-measurement-observation-event` command. It fills one
release's `MeasurementObservation` rows of `hm.event` in `bdc_dp_hm_index` from the
`MeasurementObservation` objects that the [`load`](README-LOAD.md) command stored in a
json_object table. It's an event command like
[`parse-condition-event`](README-PARSE-CONDITION-EVENT.md), and a parse-x command like
[`parse-participant-ordinal`](README-PARSE-PARTICIPANT-ORDINAL.md), and takes the same
options as both.

Run `parse-participant-ordinal` for the release first: each event's `ordinal` is its
participant's in `hm.participant_ordinal`.

## Columns

Per `MeasurementObservationEvent` in `schema/db/hm_index.yaml`. Values are copied as they
are, without recoding.

| `hm.event` column | value |
|---|---|
| `release` | the `RELEASE` argument |
| `source_record_id` | `id` |
| `source_class` | `MeasurementObservation` |
| `source_file` | the name of the file the object was loaded from, without its directories |
| `ordinal` | the `hm.participant_ordinal` ordinal of `associated_participant`, in the same release |
| `visit_id` | `associated_visit` |
| `age_start_days` | `age_at_observation` |
| `age_start_slot` | `age_at_observation`, always (the slot `age_start_days` comes from) |
| `concept` | `observation_type`, or `N/A` when missing |
| `value_numeric` | `value_quantity.value_decimal`, else `value_quantity.value_integer` |
| `value_operator` | `value_quantity.operator`, as written (e.g. `<`, not `LESS_THAN`) |
| `unit` | `value_quantity.unit`, as written |
| `record_provenance`, `age_end_days`, `status`, `relationship` | NULL: MeasurementObservation has no such slots |

A value that's null or blank counts as missing.

- **Non-numeric values:** an observation whose value isn't a number is still written,
  with `value_numeric` NULL. That covers a `value_quantity` with only `value_concept`
  (e.g. "normal weight"), and `value_string`, `value_boolean` or `value_enum`. Those
  values have no column.
- **Fields with no column:** `method_type`, `qualifier`, `associated_assay` and
  `value_quantity.id`.
- **Exact numbers:** numbers are read exactly, never through floating point. A
  `value_decimal` of `5.40` is stored as `5.40`, and a 30-digit decimal keeps all its
  digits. Ages must be whole numbers of days: `24090` and `24090.0` are both written as
  24090.
- **No recoding or checks:** operators aren't converted to `QuantityOperatorEnum` names.
  Units aren't normalized; the `unit_inconsistent` release check covers that after UCUM
  normalization. Concepts aren't checked against any vocabulary.

## What the command does

1. In one transaction on `bdc_dp_hm_index`, it calls `hm.create_release_partitions(RELEASE)`,
   which creates the release's partitions that don't exist yet.
2. It checks that the release has participant ordinals. If there are none, it stops and
   changes nothing: run `parse-participant-ordinal` first.
3. It deletes the release's `MeasurementObservation` rows from `hm.event`. Other classes'
   rows (Condition, ...) and other releases stay.
4. It streams the `MeasurementObservation` objects from the source, in one read-only
   snapshot, and copies their rows in with `COPY`. Then it commits; a failure rolls it
   all back.

### Missing and bad values

| case | what happens |
|---|---|
| `observation_type` missing | written as `N/A`, counted in the log (INFO) |
| any other value missing | NULL |
| `value_decimal` and `value_integer` both set and different | `value_decimal` written, counted in the log (INFO); the `quantity_value_conflict` release check reports it too |
| `associated_participant` missing, or not in `hm.participant_ordinal` for the release | record skipped, logged (WARN) |
| `value_quantity` present but not an object | record skipped, logged |
| `value_decimal` or `value_integer` not a number (e.g. `"5.4"`), or `value_integer` not whole | record skipped, logged |
| `age_at_observation` not a whole number (`1.5`, `"12"`) or out of `integer` range | record skipped, logged |
| an object or list where one value belongs (e.g. `unit: [mg]`) | record skipped, logged |
| the same id loaded from several files with different content | record skipped (every copy), logged |
| the same id loaded from several files with the same content | written once, with the first file name in byte order |

Each log line gives the count and up to five example ids. A record is counted under its
first problem only. Skipped records don't change the exit status.

### Memory

Memory doesn't grow with the number of participants or observations:

- **Reading:** the source is read through a cursor, 10,000 rows at a time.
- **Writing:** the rows go to the target with `COPY` in 64 KB chunks.
- **Ordinals:** they're looked up 10,000 observations at a time, with one query per
  batch: `participant_id = ANY (...)` on `hm.participant_ordinal`'s unique
  `(release, participant_id)` index. The lookup runs on a second connection to the
  target, since the first one is busy with the `COPY`.

The work that grows with the data happens on the database servers:

- **Source:** the source server sorts every `MeasurementObservation` object by id, in
  byte order, to find the same id in several files. That order can't use the table's
  index, so for large releases the sort uses disk (temp files), and a server
  `temp_file_limit` lower than it makes the command fail.
- **Target:** the delete and the copy are one transaction, so the release's old rows
  stay readable until it commits. That costs WAL in proportion to the rows, leaves the
  deleted rows as dead space until autovacuum, and keeps `hm.event`'s primary key and 3
  indexes up to date row by row during the `COPY`.

### The sample data

With the bundled `study_one` and `study_two` data, all 30,648 observations are written
and none skipped. Two things show in the results; both come from the data:

- **BMI as a concept:** BMI (`OMOP:3038553`) in study two has a `value_concept` ("normal
  weight", "over weight") instead of a number, so its 2,373 rows have no `value_numeric`
  and no unit.
- **Values missing in the data:** about 0.5% of the other observations have a unit but
  no `value_decimal`, so their `value_numeric` is NULL.

## Usage

```
java -jar target/app.jar parse-measurement-observation-event --source.db.name=DATABASE [OPTIONS] RELEASE
java -jar target/app.jar parse-measurement-observation-event --help
```

```bash
PGPASSWORD='rebuild_job password' java -jar target/app.jar parse-measurement-observation-event \
    --source.db.name=dp_source --source.db.user=me --source.db.password='my password' 2026.10
```

`RELEASE` is letters, digits, `.`, `_` and `-`, up to 31 characters, starting with a
letter or digit. The options are the same as the other parse-x commands', and the command
has none of its own:

| option | default | meaning |
|---|---|---|
| `--db.name=DATABASE` | `bdc_dp_hm_index` | target database |
| `--db.user=USER` | `rebuild_job` | user to connect as |
| `--db.password=PASSWORD` | `PGPASSWORD`, else none | its password |
| `--db.host=HOST` | `localhost` | |
| `--db.port=PORT` | `PGPORT`, else `5432` | |
| `--source.db.name=DATABASE` | *(required)* | database the objects were loaded into |
| `--source.db.user=USER` | `--db.user` | |
| `--source.db.password=PASSWORD` | the target's password | |
| `--source.db.host=HOST` | `--db.host` | |
| `--source.db.port=PORT` | `--db.port` | |
| `--source.schema=NAME` | `dp_data` | the table's schema, as `load`'s `--load.schema` |
| `--source.table=NAME` | `json_object` | the table, as `load`'s `--load.table` |

## Output

```
INFO  ... Filling release 2026.10 of hm.event (MeasurementObservation) in database bdc_dp_hm_index on localhost:5432 as rebuild_job, from "dp_data"."json_object" in database dp_source on localhost:5432 as me
INFO  ... MeasurementObservation records 3 with no observation_type (written as N/A) (e.g. m3, m8, m9)
WARN  ... Skipped MeasurementObservation records 1 with a bad value_quantity.value_decimal (not a number) (e.g. m4)
INFO  ... Filled release 2026.10 of hm.event (MeasurementObservation): 30647 MeasurementObservation events written, 1 records skipped (30648 rows replaced)
```

### Exit status

| status | meaning |
|---|---|
| `0` | the rows were written (some records may have been skipped: see the log) |
| `1` | the release has no participant ordinals, or a statement failed; nothing was changed |
| `2` | usage error, PostgreSQL unavailable (including a wrong password), or a database is missing |

For other errors, see [parse-participant-ordinal's troubleshooting](README-PARSE-PARTICIPANT-ORDINAL.md#troubleshooting).

## In the code

The command is `db.parse.ParseMeasurementObservationEventCommand`. It only maps a
MeasurementObservation object to its row: the columns above, the `N/A` for
`observation_type`, and the note for differing values. Everything else is shared by the
event commands in `db.parse.EventParseCommand`, and by every parse-x command in
`db.parse.ReleaseParseCommand` (see
[parse-condition-event](README-PARSE-CONDITION-EVENT.md#in-the-code)).

## Running the PostgreSQL tests

`ParseMeasurementObservationEventCommandPgTest` runs `bootstrap --bootstrap.clean` and
`setup-db hm` before each test, then the parse-x commands as `rebuild_job`. Its source
table is in a throwaway schema of `PG_TEST_DB`. It uses the same opt-in as the other
destructive tests; use a disposable server:

```bash
PG_TEST_BOOTSTRAP=true PG_TEST_DB=postgres PG_TEST_USER=postgres PG_TEST_PASSWORD='...' ./mvnw test
```

`ParseMeasurementObservationEventCommandTest` checks the column mapping and needs no
database.
