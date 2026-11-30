# Setting up the database schemas in PostgreSQL

The service jar has a `setup-db` command. It creates the schemas by running the two
schema scripts bundled in the jar, each in its own database:

| script | file in the jar | database | schemas |
|---|---|---|---|
| `metadata` | `db/metadata.sql` | `bdc_dp_metadata` | `catalog`: releases, terms, studies, consent meaning and eligibility; `access`: accounts, entitlements, the query ledger |
| `hm` | `db/hm_index.sql` | `bdc_dp_hm_index` | `hm`: participant-level projection, partitioned by release, and the release partition functions |

The scripts in the jar are exact copies of `schema/db/metadata.sql` and
`schema/db/hm_index.sql`. A unit test fails the build if they differ.

The command runs these scripts and does nothing else. It doesn't create databases,
roles or grants. Those come from the [`bootstrap`](../schema/db/README-bootstrap.md#the-jars-bootstrap-command)
command, which runs `schema/db/bootstrap.sql`. So the order on a new server is:

| Step | Command | Connects as |
|---|---|---|
| 1 | `bootstrap` | a server administrator |
| 2 | `setup-db` | `deploy_migrations` (the default) |

## Quick start

```bash
# 1. Build the jar (once, and after code changes)
./mvnw -DskipTests package

# 2. Bootstrap the server, as an administrator, and give deploy_migrations a password
PGPASSWORD='admin password' java -jar target/app.jar bootstrap --db.host=HOST --db.name=postgres --db.user=postgres
psql -h HOST -U postgres -d postgres -c '\password deploy_migrations'

# 3. Create the schemas: both scripts, as deploy_migrations
PGPASSWORD='deploy_migrations password' java -jar target/app.jar setup-db --db.host=HOST

# Or just one of them
java -jar target/app.jar setup-db --db.host=HOST metadata
java -jar target/app.jar setup-db --db.host=HOST hm
```

On Azure, `deploy_migrations` is an Entra principal. Use a token as its password:
`export PGPASSWORD="$(az account get-access-token --resource-type oss-rdbms --query accessToken -o tsv)"`.

## Prerequisites

- **Java 21+.**
- **PostgreSQL 16 or later.**
- **The server is bootstrapped.** The roles, `bdc_dp_metadata` and `bdc_dp_hm_index`
  exist, and `deploy_migrations` can log in. If a database is missing, the command
  stops (see [Exit status](#exit-status)).
- **The schemas don't exist yet.** The scripts create their objects without checking,
  so a script fails on a database that already has its schemas, and changes nothing.

## Why `deploy_migrations`

`bootstrap.sql` makes `bdc_dp_owner` the owner of both databases, and creates it as
`NOLOGIN`, so no one can log in as it. `deploy_migrations` can log in, and
`bootstrap.sql` sets `ALTER ROLE deploy_migrations IN DATABASE ... SET role = 'bdc_dp_owner'`
for both databases. Every session it opens there runs as `bdc_dp_owner`, so everything
the scripts create belongs to `bdc_dp_owner`, and the scripts' `ALTER DEFAULT PRIVILEGES
FOR ROLE bdc_dp_owner` works. See
[README-bootstrap.md](../schema/db/README-bootstrap.md#acting-as-the-owner).

To connect as another user, pass `--db.user`. On a development server, that can be a
superuser. Objects then belong to whichever role that session runs as.

## What the command does

It runs the scripts in a fixed order, `metadata` then `hm`. With no script named, it
runs both. Naming one or both runs just those, still in that order. For each script it
connects to that script's database and sends the whole script as one statement. The
server runs it as **one implicit transaction**, so a script that fails changes nothing.
If one fails, the script after it doesn't run, and the one before it stays committed.

Running a script again on a database that already has its schemas fails at the first
`CREATE SCHEMA` and changes nothing.

## Usage

```bash
java -jar target/app.jar setup-db [OPTIONS] [SCRIPT...]
java -jar target/app.jar setup-db --help
```

`SCRIPT` is `metadata`, `hm`, or both. The default is both.

### Connection

These are the same options as the [`load`](README-LOAD.md) and `bootstrap` commands, with
two differences. `--db.user` has a default, and there's no `--db.name`, because each
script has its database. Passing `--db.name` is an error.

| option | default | meaning |
|---|---|---|
| `--db.user=USER` | `deploy_migrations` | user to connect as |
| `--db.password=PASSWORD` | `PGPASSWORD`, else none | its password |
| `--db.host=HOST` | `localhost` | |
| `--db.port=PORT` | `PGPORT`, else `5432` | |

### Options

| option | default | meaning |
|---|---|---|
| `--setup.metadata-db=NAME` | `bdc_dp_metadata` | database `metadata` runs in |
| `--setup.hm-db=NAME` | `bdc_dp_hm_index` | database `hm` runs in. `hm_index.sql` grants `TEMPORARY` on `bdc_dp_hm_index` by name, so that database must exist anyway. |
| `--logging.level.gov.nih.nhlbi.bdc=LEVEL` | `INFO` | |

### Without building the jar

```bash
./mvnw spring-boot:run -Dspring-boot.run.arguments="setup-db --db.host=HOST hm"
```

## Output

The log goes to standard output.

```
INFO ... SetupDbCommand : Setting up metadata, hm as deploy_migrations on localhost:5432
INFO ... SetupDbCommand : Running metadata (db/metadata.sql) in database bdc_dp_metadata on localhost:5432 as deploy_migrations
INFO ... SetupDbCommand : Ran metadata in bdc_dp_metadata
INFO ... SetupDbCommand : Running hm (db/hm_index.sql) in database bdc_dp_hm_index on localhost:5432 as deploy_migrations
INFO ... SetupDbCommand : Ran hm in bdc_dp_hm_index
INFO ... SetupDbCommand : Set up metadata, hm
```

```
ERROR ... SetupDbCommand : Script hm failed; its transaction was rolled back, it changed nothing: ERROR: schema "hm" already exists
```

### Exit status

| status | meaning |
|---|---|
| `0` | every script ran |
| `1` | a script failed and was rolled back (see the `ERROR` line). The script before it stays committed; the one after it didn't run. |
| `2` | usage error (an unknown script, `--db.name`, a bad number), PostgreSQL unavailable (including a wrong password), or a database is missing |

## Troubleshooting

| message | cause / fix |
|---|---|
| `setup-db: unknown scripts: ...` | Name `metadata`, `hm` or both, or none for both. |
| `setup-db: --db.name isn't used` | Each script runs in its own database. Use `--setup.metadata-db` or `--setup.hm-db` to change one. |
| `Stopped: database ... does not exist; run the bootstrap command first` | The server isn't bootstrapped. Run `bootstrap` as an administrator. |
| `Stopped: PostgreSQL is unavailable: ... password authentication failed for user "deploy_migrations"` | Login roles have no password until one is set. As the administrator: `\password deploy_migrations`. |
| `Stopped: PostgreSQL is unavailable: ...` (other) | Wrong host or port, or the server is down. See [load's troubleshooting](README-LOAD.md#troubleshooting). |
| `permission denied for database ...` | The user has no `CONNECT` on that database. `bootstrap.sql` grants it to `deploy_migrations`; re-run `bootstrap`. |
| `schema "..." already exists` | The database already has that script's schemas. On a development server, drop them (`DROP SCHEMA hm CASCADE;`), or start over with `bootstrap --bootstrap.clean`. |
| `must be member of role "bdc_dp_owner"` / `permission denied ...` | The session doesn't run as `bdc_dp_owner`. Connect as `deploy_migrations` after `bootstrap`, or as a superuser on a development server. |

## Re-runnable versions

`src/main/resources/db/hm_index-enhanced.sql` and `metadata-enhanced.sql` are versions
of the two scripts that are safe to run again: each is one explicit transaction,
creates only what's missing, adds missing columns, creates missing roles `NOLOGIN`,
grants `TEMPORARY` on the current database instead of `bdc_dp_hm_index`, and stops
without changing anything when an existing table or index differs. `setup-db` doesn't
run them. To try one by hand:

```bash
psql -v ON_ERROR_STOP=1 -U deploy_migrations -d bdc_dp_hm_index -f src/main/resources/db/hm_index-enhanced.sql
```

## Running the PostgreSQL tests

`SetupDbCommandPgTest` runs the way deployment does. Before each test it runs
`bootstrap --bootstrap.clean`, gives `deploy_migrations` a password, and then runs
`setup-db` as `deploy_migrations`. That drops and recreates both databases and the
roles, so it uses the same opt-in as `BootstrapCommandPgTest` and needs a superuser.
Use a disposable server:

```bash
PG_TEST_BOOTSTRAP=true PG_TEST_DB=postgres PG_TEST_USER=postgres PG_TEST_PASSWORD='...' ./mvnw test
```

`SetupDbCommandTest` needs no database. It checks the command-line handling, each
script's database, and that the bundled scripts are still identical to the ones in
`schema/db`.
