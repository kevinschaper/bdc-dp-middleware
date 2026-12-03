# BDC Data Portal Cohort Builder Service

## Build and run

### IntelliJ IDEA

1. **File > Open** and select the project folder. IntelliJ imports the Maven project automatically.
2. **File > Project Structure > Project**: set the SDK to a JDK 21 install and the language level to 21.
3. Open `src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/BdcDpCohortBuilderApplication.java` and click
   the green arrow next to the class, or use the generated **DataPortalMiddlewareApplication** run
   configuration.
4. Wait for `Started BdcDpCohortBuilderApplication` in the Run window, then open
   <http://localhost:8080/cb/graphiql>.

### PowerShell

```powershell
# from the project folder
mvn clean package
java -jar .\target\app.jar

# or, without packaging
mvn spring-boot:run
```

Check it is up and running:

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
```

Then open <http://localhost:8080/cb/graphiql>

## Load JSON objects into PostgreSQL

The jar can also load files of JSON objects (YAML, JSON, NDJSON) into a PostgreSQL
`jsonb` table in a database and as a user you name:
`java -jar target/app.jar load --db.name=DATABASE --db.user=USER <file-or-dir>`. Each
object's study is the name of the directory its file is in, and the table's key is
`(study, type, id)`. See
[readmes/README-LOAD.md](readmes/README-LOAD.md) for options, behavior and troubleshooting.

## Bootstrap a PostgreSQL server

`java -jar target/app.jar bootstrap --db.name=postgres --db.user=ADMIN` prepares a
PostgreSQL 16+ server for the schema scripts. It runs
[`src/main/resources/db/bootstrap.sql`](src/main/resources/db/bootstrap.sql), bundled in
the jar, which creates the roles, the databases `bdc_dp_metadata` and `bdc_dp_hm_index`, and their grants. The middleware
logs in as `middleware` and switches to `api_search`, `api_counting` or `api_public` with
`SET ROLE`; those three don't log in. It's safe to re-run, and it needs no `psql`. `--bootstrap.clean` first drops everything the script
creates (development servers only); a role it can't drop is kept, with a warning. The
password comes from `--db.password` or `PGPASSWORD`, and the port from `--db.port` or
`PGPORT`, else 5432. It takes the same connection options as `load`. See
[readmes/README-bootstrap.md](readmes/README-bootstrap.md#the-jars-bootstrap-command).

## Set up the database schemas in PostgreSQL

`java -jar target/app.jar setup-db [metadata] [hm]` creates the schemas after
`bootstrap`. It runs the jar's exact copies of `schema/db/metadata.sql` (in
`bdc_dp_metadata`) and `schema/db/hm_index.sql` (in `bdc_dp_hm_index`): both by default,
or the ones named. It connects as `deploy_migrations` by default, which `bootstrap.sql`
makes act as `bdc_dp_owner`, and does no other setup. A script that fails changes
nothing. The password comes from `--db.password` or `PGPASSWORD`, and the port from
`--db.port` or `PGPORT`. See
[readmes/README-SETUP-DB.md](readmes/README-SETUP-DB.md).

The schema was last updated to add the fixed public table `hm.public_summary`, two release
checks and the `middleware` role. What changed and what's still to do (Java and tests):
[readmes/README-SCHEMA-UPDATE-PUBLIC-SUMMARY.md](readmes/README-SCHEMA-UPDATE-PUBLIC-SUMMARY.md).

`deploy_migrations` changes the schemas and `rebuild_job` loads each release's data. What
each one can do and when to use it:
[readmes/README-ROLES-DEPLOY-VS-REBUILD.md](readmes/README-ROLES-DEPLOY-VS-REBUILD.md).

Copying this work into another repo: which files aren't in `dev`, what each is for, what
it needs, and why only `load` and the SQL files are needed now:
[readmes/README-FILES-TO-COPY.md](readmes/README-FILES-TO-COPY.md).

## Number a release's participants

`java -jar target/app.jar parse-participant-ordinal --source.db.name=DATABASE RELEASE`
fills `RELEASE`'s partition of `hm.participant_ordinal` from the `Participant` objects
that `load` put in `dp_data.json_object` of the source database. It creates the release's
`hm` partitions if they're missing, replaces the release's rows in one transaction, and
numbers participants from 1 by consent group, study and id. It connects to
`bdc_dp_hm_index` as `rebuild_job` by default. See
[readmes/README-PARSE-PARTICIPANT-ORDINAL.md](readmes/README-PARSE-PARTICIPANT-ORDINAL.md).

## Fill a release's Condition events

`java -jar target/app.jar parse-condition-event --source.db.name=DATABASE RELEASE`, run
after `parse-participant-ordinal`, fills `RELEASE`'s `Condition` rows of `hm.event` from
the loaded `Condition` objects, with each participant's ordinal. It takes the same
options, replaces only the release's `Condition` rows, writes `N/A` for a missing concept
or relationship, and skips and logs records with bad values or unknown participants. See
[readmes/README-PARSE-CONDITION-EVENT.md](readmes/README-PARSE-CONDITION-EVENT.md).

## Fill a release's MeasurementObservation events

`java -jar target/app.jar parse-measurement-observation-event --source.db.name=DATABASE RELEASE`
does the same for `MeasurementObservation` objects: `observation_type` is the concept,
`value_quantity`'s `value_decimal` (else `value_integer`), `operator` and `unit` are the
value, and only the release's `MeasurementObservation` rows are replaced. See
[readmes/README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md](readmes/README-PARSE-MEASUREMENT-OBSERVATION-EVENT.md).

## Fill participant tables with SQL files

`src/main/resources/db/parse/` has SQL files that fill `hm` tables entirely in SQL, for a
source json_object table in the same database as `hm`. Run them in psql or pgAdmin after
`SET parse.release = '...'`:

- `participant_ordinal.sql`: the SQL equivalent of `parse-participant-ordinal`. See
  [readmes/README-SQL-PARTICIPANT-ORDINAL.md](readmes/README-SQL-PARTICIPANT-ORDINAL.md).
- `participant_attribute.sql`: fills `hm.participant_attribute` (sex, ethnicity, race,
  ages) for participants already numbered. See
  [readmes/README-SQL-PARTICIPANT-ATTRIBUTE.md](readmes/README-SQL-PARTICIPANT-ATTRIBUTE.md).
- `condition_event.sql`: the SQL equivalent of `parse-condition-event`. Fills the
  release's `Condition` rows of `hm.event`, with each participant's ordinal from
  `hm.participant_ordinal`. See
  [readmes/README-SQL-CONDITION-EVENT.md](readmes/README-SQL-CONDITION-EVENT.md).
- `measurement_observation_event.sql`: the SQL equivalent of
  `parse-measurement-observation-event`. Fills the release's `MeasurementObservation`
  rows of `hm.event` the same way. See
  [readmes/README-SQL-MEASUREMENT-OBSERVATION-EVENT.md](readmes/README-SQL-MEASUREMENT-OBSERVATION-EVENT.md).
- `drug_exposure_event.sql`: fills the release's `DrugExposure` rows of `hm.event` the
  same way (no command does this yet). See
  [readmes/README-SQL-DRUG-EXPOSURE-EVENT.md](readmes/README-SQL-DRUG-EXPOSURE-EVENT.md).
- `release_check_pass_all.sql`: development only. Records all of a release's checks in
  `hm.release_check` as passed, without checking anything, so `search` will serve it. See
  [readmes/README-SQL-RELEASE-CHECK-PASS-ALL.md](readmes/README-SQL-RELEASE-CHECK-PASS-ALL.md).

## Routing

The service name is `bdc-data-portal-cohort-builder-service`. The cohort builder UI
sends GraphQL requests to `POST /api/cb/open/query` through DP-Core. DP-Core must forward
the full path unchanged.

## Endpoints

| Endpoint                         | Purpose                                                   |
|----------------------------------|-----------------------------------------------------------|
| `POST /api/cb/open/query`        | Existing public GraphQL operations                        |
| `GET /cb/graphiql`               | Interactive, schema-aware documentation and query console |
| `GET /actuator/health`           | Overall health                                            |
| `GET /actuator/health/liveness`  | OpenShift liveness probe                                  |
| `GET /actuator/health/readiness` | OpenShift readiness probe                                 |

### Queries

Always available:

| Query                         | Returns                                                                                                                        |
|-------------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `terms(query, limit, offset)` | `TermResults` - one paginated list: matching BDC concepts with specification coverage first, then ranked concepts from Monarch |
| `autocomplete(query)`         | `AutocompleteResults` - Monarch's suggestions unchanged, no BDC data, no pagination                                            |
| `health`                      | `Health!` - process status only                                                                                                |
| `summary`                     | `SummaryResponse` - participant counts for a cohort, study by study                                                            |

## PostgreSQL experiment

`search(filter, focus)` returns the same summary contract from PostgreSQL and is independent of the existing Elasticsearch `summary` field.