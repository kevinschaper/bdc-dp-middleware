# Numbering a release's participants in SQL: `participant_ordinal.sql`

[`src/main/resources/db/parse/participant_ordinal.sql`](../src/main/resources/db/parse/participant_ordinal.sql)
fills one release's partition of `hm.participant_ordinal` from the `Participant` objects
in a json_object table, entirely in SQL. It's the SQL equivalent of the
[`parse-participant-ordinal`](README-PARSE-PARTICIPANT-ORDINAL.md) command and gives the
same rows. It differs in one way: the source table has to be in the same database as
`hm`, usually `bdc_dp_hm_index`. The command can read it from another database.

It's a standalone file. The jar bundles it, but no command runs it yet.

## Before you run it

- **The `hm` schema:** `bdc_dp_hm_index` has it (`setup-db hm`).
- **The source table:** `load` has put the release's objects in a json_object table in
  the same database, for example with `--db.name=bdc_dp_hm_index --load.schema=dp_data`.
- **Permissions:** the user running it can read that table. `rebuild_job` already has
  `INSERT`/`DELETE` on `hm` and `EXECUTE` on `hm.create_release_partitions`. It needs:

  ```sql
  GRANT USAGE ON SCHEMA dp_data TO rebuild_job;
  GRANT SELECT ON dp_data.json_object TO rebuild_job;
  ```

## Running it

The inputs are session settings, set with `SET` before the file runs in the same session:

| Setting | Default | Meaning |
|---|---|---|
| `parse.release` | *(required)* | The release: letters, digits, `.`, `_` and `-`, up to 31 characters, starting with a letter or digit |
| `parse.default_consent_group` | none | Consent group for participants without a `consent_group_id`; without it they're an error |
| `parse.source_schema` | `dp_data` | Schema of the json_object table |
| `parse.source_table` | `json_object` | The json_object table |

```bash
psql -v ON_ERROR_STOP=1 -h HOST -d bdc_dp_hm_index -U rebuild_job \
     -c "SET parse.release = '2026.10'" \
     -c "SET parse.default_consent_group = 'phs000001.c1'" \
     -f src/main/resources/db/parse/participant_ordinal.sql
```

In pgAdmin's Query Tool, run the `SET` statements and then the file. The messages show
in the Messages tab.

- **Why settings, not psql variables:** psql variables (`:'release'`) would work only in
  psql. Settings work the same in psql, pgAdmin and JDBC, and the jar's psql runner
  (`PsqlScript`) doesn't put variables into SQL text.
- **Settings last for the session:** in a session that stays open, as in pgAdmin, the
  last `SET` still applies. Set `parse.release` again before each run, and
  `RESET parse.default_consent_group` when you no longer want a default.

## What it does

The whole file is one `DO` block, so it's all or nothing: an error anywhere rolls
everything back, without `BEGIN`/`COMMIT`.

1. Checks the settings: `parse.release` must be set and a valid name.
2. Checks every participant. If any has no study, no consent group, or copies with
   different ones, it stops with an error listing them and changes nothing.
3. Calls `hm.create_release_partitions(release)`, which creates the release's `hm`
   partitions that don't exist yet. Since `hm.public_summary` was added, that includes
   an empty partition of it; nothing here fills it.
4. Deletes the release's rows from `hm.participant_ordinal`.
5. Inserts one row per participant. Ordinals come from `row_number()`, in order of
   consent group, then study, then participant id.

## Mapping

| `hm.participant_ordinal` column | value |
|---|---|
| `release` | `parse.release` |
| `ordinal` | 1, 2, 3, ... in order of `consent_group`, `research_study_id`, `participant_id`, all compared byte by byte (`COLLATE "C"`) |
| `participant_id` | the object's `id` |
| `research_study_id` | `member_of_research_study` |
| `consent_group` | `consent_group_id`, else `parse.default_consent_group` |

Only rows with `type = 'Participant'` are read. Values are trimmed, and a blank value
counts as missing.

- **Contiguous ordinals:** each consent group's participants get one unbroken run of
  ordinals, which the consent-group ranges in `hm.group_range` rely on.
- **Byte order:** the order is the same on every server, whatever its collation, so a
  re-run on the same data numbers it the same way. Under `en_US`, `P1` and `p1` sort
  differently than in byte order; the comparison test included ids like these.
- **Copies:** the same object loaded from several files (identical content) counts once. Since `load` keys rows by `(study, type, id)`, copies come from different studies.

## Problems

| Case | What happens |
|---|---|
| `parse.release` not set | error: `parse.release is not set: SET parse.release = 'RELEASE' first` |
| invalid release name | error: `invalid release name: ...` |
| participant with no `member_of_research_study` | stops, nothing written |
| participant with no `consent_group_id` and no default | stops, nothing written, with a hint to set `parse.default_consent_group` |
| copies of one id with different studies or consent groups | stops, nothing written |

All the problems are reported together, each with a count and up to five example ids in
byte order:

```
ERROR:  Stopped, nothing was written: 2857 participants with no consent_group_id (e.g. P002f9c8c..., ...); SET parse.default_consent_group = 'ID' to use ID for those without one
```

## Output

```
NOTICE:  Filled release 2026.10 of hm.participant_ordinal from dp_data."json_object": 1000 participants, ordinals 1 to 1000 (0 rows replaced)
```

The quotes around `json_object` are harmless: the name is quoted because JSON_OBJECT is a
keyword in PostgreSQL 16.

## Performance

All the work happens on the server, in one statement:

- **Sorting:** the server de-duplicates and sorts every Participant object (`DISTINCT`,
  then the `row_number()` order). Large releases sort on disk when they exceed `work_mem`,
  and a `temp_file_limit` lower than the sort makes the file fail.
- **Source reads:** it reads the source twice, once for the check and once for the
  insert. The table's `(study, type, id)` primary key starts with `study`, so it doesn't
  help find the Participant rows: each read scans the table. On large tables, an index
  on `(type)` would let it read only one type.
- **Writes:** the delete and the insert are one transaction. The old rows stay readable
  until it commits, the deleted rows are dead space until autovacuum, and WAL grows with
  the number of rows.

## Compared with the `parse-participant-ordinal` command

| | SQL file | command |
|---|---|---|
| source table | same database as `hm` | any database (`--source.db.*`) |
| default consent group | `parse.default_consent_group` | `--parse.default-consent-group` |
| how rows are written | `INSERT ... SELECT` on the server | streamed from the source with `COPY` |
| results | same rows and ordinals | same rows and ordinals |
| messages | same checks, counts and examples; the hint names the setting instead of the option | |
| exit status | psql's (3 for a script error with `ON_ERROR_STOP`) | 0, 1 or 2 |

## How it was tested

There's no automated test yet; it was checked by hand in a throwaway PostgreSQL 16, as
`rebuild_job`. The command and the file each filled a release from the same source:
20,000 participants with mixed-case ids, identical copies from another file, blank
consent groups and a default consent group. Every ordinal, id, study and consent group
matched. Both reported the same problems for missing consent groups. A conflict stopped
the file and left the release's rows as they were. A re-run replaced the rows.
