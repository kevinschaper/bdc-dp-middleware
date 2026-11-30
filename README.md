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
| `summary`                     | `SummaryResponse` - class-first facets with per-study participant contributions                                                            |

## PostgreSQL experiment

`search(filter, focus)` returns the same summary contract from PostgreSQL and is independent of the existing Elasticsearch `summary` field.