# Filling a release's participant attributes in SQL: `participant_attribute.sql`

[`src/main/resources/db/parse/participant_attribute.sql`](../src/main/resources/db/parse/participant_attribute.sql)
fills one release's partition of `hm.participant_attribute` from the `Demography`,
`Participant` and `Visit` objects in a json_object table, entirely in SQL. It writes one
row per participant: their sex, ethnicity, race and ages, keyed by the participant's
ordinal. The columns follow `ParticipantAttribute` in
[`schema/db/hm_index.yaml`](../schema/db/hm_index.yaml), and values are copied as they
are, without recoding.

It has no command equivalent yet. It's built like
[`participant_ordinal.sql`](README-SQL-PARTICIPANT-ORDINAL.md) and runs the same way.

## Before you run it

- **Ordinals:** fill `hm.participant_ordinal` for the release first, with
  `participant_ordinal.sql` or the `parse-participant-ordinal` command. Every row here is
  keyed by ordinal. If the release has none, the file stops and writes nothing.
- **The source table:** it must be in the same database (`bdc_dp_hm_index`), and readable
  by the user running the file. The setup is the same as for `participant_ordinal.sql`.
- **Baseline visits (optional):** `hm.study_baseline` holds the release's curated
  baseline visit names. If it's empty, the baseline columns are NULL. See
  [README-BASELINE-AGE.md](README-BASELINE-AGE.md).

## Running it

| Setting | Default | Meaning |
|---|---|---|
| `parse.release` | *(required)* | The release |
| `parse.source_schema` | `dp_data` | Schema of the json_object table |
| `parse.source_table` | `json_object` | The json_object table |

```bash
psql -v ON_ERROR_STOP=1 -h HOST -d bdc_dp_hm_index -U rebuild_job \
     -c "SET parse.release = '2026.10'" \
     -f src/main/resources/db/parse/participant_attribute.sql
```

In pgAdmin's Query Tool, run the `SET` and then the file. Settings last for the session,
so set `parse.release` again before each run.

## What it does

One `DO` block, so it's all or nothing:

1. Checks `parse.release`.
2. Calls `hm.create_release_partitions(release)`.
3. Stops if the release has no rows in `hm.participant_ordinal`. Since the whole block
   is one statement, the partitions from step 2 are rolled back too.
4. Deletes the release's rows from `hm.participant_attribute`.
5. Runs one `WITH ... INSERT ... SELECT` that:
   - sorts each Demography record as usable or skipped, with the reason;
   - combines each participant's usable records, `age_at_index` and baseline visit;
   - inserts one row for every participant in the release's `hm.participant_ordinal`;
   - returns the log lines, from the same pass.
6. Prints the log lines and a summary.

### Joining to the ordinal

`hm.participant_attribute` has no participant id column; rows are keyed by
`(release, ordinal)`. The insert's first step, `po`, reads the release's
`hm.participant_ordinal` rows. Each source record joins it on participant id, and the
insert takes `ordinal` from there. That join uses `hm.participant_ordinal`'s unique
`(release, participant_id)` index.

There's no temporary table. One wouldn't work anyway: `rebuild_job` has no `TEMPORARY`
privilege on `bdc_dp_hm_index`. A data-modifying CTE also lets one statement both insert
the rows and return the log lines.

## Mapping

| `hm.participant_attribute` column | value |
|---|---|
| `release` | `parse.release` |
| `ordinal` | the participant's ordinal in `hm.participant_ordinal` for the release |
| `sex` | `Demography.sex` of the participant's records, when all their non-blank values agree; else NULL |
| `ethnicity` | `Demography.ethnicity`, the same way |
| `race` | the union of the records' `Demography.race` values, distinct and sorted in byte order; NULL when there are none |
| `age_at_index_days` | `Participant.age_at_index` |
| `baseline_visit_id` | the `id` of the participant's Visit whose `name` equals `hm.study_baseline.baseline_visit_name` for their study in the release |
| `age_at_baseline_days` | that Visit's `age_at_visit_start` |

General rules:

- **Which participants:** every participant in the release's `hm.participant_ordinal`
  gets a row, even with no Demography records (then `sex`, `ethnicity` and `race` are
  NULL).
- **Links:** a Demography or Visit belongs to the participant named by its
  `associated_participant`.
- **Trimming:** values are trimmed, and blank values count as missing. Visit names are
  trimmed before matching, so `" EXAM 1 "` matches `EXAM 1`.
- **Race:** a single value (`race: OMOP:8527`) and a list (`race: [OMOP:8527]`) are both
  accepted.
- **No recoding:** values are copied as they are. The bundled data has OMOP codes such as
  `OMOP:8507`, and those are what's stored. Checking them against the enums is the
  `enum_value_invalid` release check's job.
- **Copies:** identical copies of an object loaded from several files count once. Since `load` keys rows by `(study, type, id)`, copies come from different studies.

### Disagreeing Demography records

A participant can have several Demography records, one per visit. They're combined as
`ParticipantAttribute` describes:

- **`sex` and `ethnicity`:** set only when every non-blank value agrees. Otherwise they
  are NULL, so the participant is counted under no value rather than under one of them,
  and logged. The `demography_conflict` release check reports these too.
- **`race`:** the union, so counts by race can add up to more than the participant count.

### Ages

- **Format:** ages must be whole numbers within `integer` range; `24090` and `24090.0`
  are both fine.
- **`age_at_index_days`:** NULL when it's missing, isn't a whole number, or differs
  between copies of the Participant object (the last two are logged).
- **`age_at_baseline_days`:** NULL when the study has no `hm.study_baseline` row, or the
  participant has no visit with that name. If the visit's age is bad, the visit id is
  still written, with a NULL age.
- **Several matching visits:** the one with the earliest age is used (ties broken by id
  in byte order), and the participant is logged. This is a provisional choice; see
  [README-BASELINE-AGE.md](README-BASELINE-AGE.md).

## Problems

| Case | What happens |
|---|---|
| `parse.release` not set, or an invalid name | error, nothing written |
| no participants in `hm.participant_ordinal` for the release | error, nothing written |
| Demography with no `associated_participant` | record skipped (WARNING) |
| Demography whose participant isn't in the release's `hm.participant_ordinal` | record skipped (WARNING) |
| Demography with an object or list as `sex` or `ethnicity` | record skipped (WARNING) |
| Demography whose `race` is an object, or a list containing objects or lists | record skipped (WARNING) |
| copies of one Demography id with different content | record skipped, every copy (WARNING, counted once) |
| participant's Demography records disagree on sex or ethnicity | that value NULL (NOTICE) |
| `age_at_index` not a whole number in range | NULL (NOTICE) |
| copies of a Participant with different `age_at_index` | NULL (NOTICE) |
| several baseline visits | the earliest written (NOTICE) |

A record is counted under its first problem only. Each line gives the count and up to
five example ids in byte order: record ids for skipped records, participant ids for the
others.

## Output

From a test run with added edge cases:

```
NOTICE:  1 participants whose Demography records disagree on sex or ethnicity (written as NULL) (e.g. 005f1434-...)
NOTICE:  1 participants with a bad age_at_index (written as NULL) (e.g. 0189f803-...)
NOTICE:  1 participants with different age_at_index in different copies (written as NULL) (e.g. 019857b7-...)
NOTICE:  1 participants with several baseline visits (the earliest written) (e.g. 019b447b-...)
WARNING:  Skipped 1 Demography records with a bad sex (not a single value) (e.g. d-bad-sex)
WARNING:  Skipped 1 Demography records with an associated_participant not in hm.participant_ordinal for the release (e.g. d-unknown)
WARNING:  Skipped 1 Demography records with different content in different objects with the same id (e.g. d-conflict)
NOTICE:  Filled release 2026.10 of hm.participant_attribute from dp_data."json_object": 1000 participants (1000 rows replaced)
```

## The sample data

With the bundled `study_one` and `study_two` data, all 1,000 participants get a row, and
none of their Demography records is skipped:

- **Demography:** each participant has one Demography record, so there are no
  disagreements.
- **Coded values:** `sex`, `ethnicity` and `race` are OMOP codes (`OMOP:8507`,
  `OMOP:38003564`, `{OMOP:8527}`).
- **Ages:** `age_at_index_days` is NULL for everyone, because no Participant has
  `age_at_index`. The baseline columns are NULL too: no Visit has a `name`, and
  `hm.study_baseline` is empty.

## Performance

Everything runs on the server, in one statement:

- **Source reads:** the source table is read for Demography, Participant and Visit rows,
  each de-duplicated with `DISTINCT` on `(id, data)`.
- **Grouping and joins:** grouping per participant, and the joins on `participant_id`,
  are hash or sort operations. Large releases can use temp files, within the server's
  `work_mem` and `temp_file_limit`.
- **Writes:** the delete and the insert are one transaction, as in
  `participant_ordinal.sql`.

## Known issues and open decisions

- **Coded values vs. enum names:** the data stores OMOP codes, but the PostgreSQL search
  code (`PostgresSearchService`) accepts only enum names such as `MALE`. It fails on
  these rows with "Invalid demographic enum value.". `SummaryCodeMappings` has the pairs.
  Whether to convert to names when filling the table, or to change the search code, is
  open.
- **Baseline age:** which age summaries use, where visit names come from, and how to
  choose among several baseline visits are open. See
  [README-BASELINE-AGE.md](README-BASELINE-AGE.md).
- **Empty race:** a participant with no race values gets NULL, not an empty array. The
  test fixture (`src/test/resources/postgres/fixture.sql`) has both forms.

## How it was tested

There's no automated test yet; it was checked by hand in a throwaway PostgreSQL 16, as
`rebuild_job`:

- **Sample data:** the bundled data was loaded with `load` into
  `bdc_dp_hm_index.dp_data.json_object`, and ordinals were filled with
  `participant_ordinal.sql`. All 1,000 participants got the expected values.
- **Edge cases:**
  - a second, disagreeing Demography record, with a single-value race and a blank
    ethnicity;
  - a Demography record with a list as `sex`;
  - an unknown participant;
  - conflicting and identical copies;
  - an `age_at_index` of 16425, of 1.5, and two copies with different ages;
  - a baseline named `EXAM 1`, with two matching visits for one participant (one of them
    with spaces around the name) and a non-matching visit for another.

  Each gave the row and log line above.
- **Re-run:** a re-run replaced the rows.
- **Missing ordinals:** a release without ordinals stopped with nothing written.
