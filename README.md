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
`java -jar target/app.jar load --db.name=DATABASE --db.user=USER <file-or-dir>`. See
[readmes/README-LOAD.md](readmes/README-LOAD.md) for options, behavior and troubleshooting.

## Bootstrap a PostgreSQL server

`java -jar target/app.jar bootstrap --db.name=postgres --db.user=ADMIN` prepares a
PostgreSQL 16+ server for the schema scripts. It runs the jar's copy of
[`schema/db/bootstrap.sql`](schema/db/bootstrap.sql), which creates the roles, the
databases `bdc_dp_metadata` and `bdc_dp_hm_index`, and their grants. It's safe to
re-run, and it needs no `psql`. `--bootstrap.clean` first drops everything the script
creates (development servers only); a role it can't drop is kept, with a warning. The
password comes from `--db.password` or `PGPASSWORD`, and the port from `--db.port` or
`PGPORT`, else 5432. It takes the same connection options as `load`. See
[schema/db/README-bootstrap.md](schema/db/README-bootstrap.md#the-jars-bootstrap-command).

## Set up the database schemas in PostgreSQL

`java -jar target/app.jar setup-db [metadata] [hm]` creates the schemas after
`bootstrap`. It runs the jar's exact copies of `schema/db/metadata.sql` (in
`bdc_dp_metadata`) and `schema/db/hm_index.sql` (in `bdc_dp_hm_index`): both by default,
or the ones named. It connects as `deploy_migrations` by default, which `bootstrap.sql`
makes act as `bdc_dp_owner`, and does no other setup. A script that fails changes
nothing. The password comes from `--db.password` or `PGPASSWORD`, and the port from
`--db.port` or `PGPORT`. See
[readmes/README-SETUP-DB.md](readmes/README-SETUP-DB.md).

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