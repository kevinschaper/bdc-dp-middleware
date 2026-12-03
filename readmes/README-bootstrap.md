# Bootstrapping a PostgreSQL server

[`bootstrap.sql`](../src/main/resources/db/bootstrap.sql) prepares a new PostgreSQL server for the two schema scripts,
`metadata.sql` and `hm_index.sql`. An administrator runs it once per server.
It creates the roles, the two databases and the database-level grants. After it
has run, the schema scripts run without errors as `deploy_migrations`, and
everything they create is owned by `bdc_dp_owner`.

The split between the two steps follows [schema/db/README.md](../schema/db/README.md#roles-and-entra-identities):
creating roles and databases needs administrator rights, which the CI/CD
pipeline's identity must not have. So this script is run by hand, and the
pipeline runs only the schema scripts.

There are three ways to run it, and they do the same thing: with `psql`, by
pasting it into pgAdmin's PSQL Tool, or with the service jar's `bootstrap`
command, which needs no `psql` (see [The jar's `bootstrap` command](#the-jars-bootstrap-command)).

| Step | Script | Run by | Connected to |
|---|---|---|---|
| 1 | `bootstrap.sql` | A server administrator | `postgres` |
| 2 | `metadata.sql` | `deploy_migrations` | `bdc_dp_metadata` |
| 3 | `hm_index.sql` | `deploy_migrations` | `bdc_dp_hm_index` |

## Quick start: plain PostgreSQL

```bash
# 1. As an administrator (a superuser such as postgres)
psql -v ON_ERROR_STOP=1 -h HOST -U postgres -d postgres -f src/main/resources/db/bootstrap.sql

# 2. Give the deployment role a password (and any app role that will log in)
psql -h HOST -U postgres -d postgres -c '\password deploy_migrations'

# 3. Create the schemas, as deploy_migrations
psql -v ON_ERROR_STOP=1 -h HOST -U deploy_migrations -d bdc_dp_metadata -f schema/db/metadata.sql
psql -v ON_ERROR_STOP=1 -h HOST -U deploy_migrations -d bdc_dp_hm_index -f schema/db/hm_index.sql
```

Step 3 can also be done with the jar's `setup-db` command. It runs both scripts,
each in its database, as `deploy_migrations` by default, and does nothing else:

```bash
export PGPASSWORD='...'   # deploy_migrations' password
java -jar target/app.jar setup-db --db.host=HOST            # both
java -jar target/app.jar setup-db --db.host=HOST metadata   # or just one
```

See [README-SETUP-DB.md](README-SETUP-DB.md).

## The jar's `bootstrap` command

`bootstrap.sql` and `bootstrap-clean.sql` live in `src/main/resources/db/`, so the
service jar bundles them, and its `bootstrap` command runs them over JDBC. They're the
only copies: they're no longer in `schema/db/`. Use it where `psql` isn't installed, for example in the
service's container image.

```bash
# Build the jar (once, and after code changes)
./mvnw -DskipTests package

# Bootstrap the server, as an administrator. Safe to re-run.
export PGPASSWORD='...'   # the administrator's password; or pass --db.password=...
java -jar target/app.jar bootstrap --db.host=HOST --db.name=postgres --db.user=ADMIN

# Development servers only: drop both databases (all their data) and the roles first
java -jar target/app.jar bootstrap --db.host=HOST --db.name=postgres --db.user=ADMIN --bootstrap.clean

# ... but keep the login roles and their passwords
java -jar target/app.jar bootstrap --db.host=HOST --db.name=postgres --db.user=ADMIN \
    --bootstrap.clean --bootstrap.drop-login-roles=false

java -jar target/app.jar bootstrap --help   # all the options
```

| Option | Meaning |
|---|---|
| `--db.name=DATABASE` | Required. The database to connect to first, usually `postgres`. |
| `--db.user=USER` | Required. The administrator: a superuser, or a role with `CREATEROLE` and `CREATEDB`. |
| `--db.password=PASSWORD` | Its password. Default: the `PGPASSWORD` environment variable, else none. |
| `--db.host=HOST`, `--db.port=PORT` | Default `localhost`, and the `PGPORT` environment variable, else `5432`. |
| `--bootstrap.clean` | Run `bootstrap-clean.sql` first (see [Starting over](#starting-over-bootstrap-cleansql-development-servers-only)). |
| `--bootstrap.drop-login-roles=false` | With `--bootstrap.clean`, keep the login roles, like `-v drop_login_roles=false`. |

The connection options are the same as those of the `load` and `setup-db`
commands. Both scripts run in one session, as if pasted one after the other
into psql, and each statement is committed as it runs, as in psql. If a
statement fails, the command stops and logs the script and line. The statements
before it stay, and both scripts are safe to re-run, so fix the cause and run
the command again. Server notices, such as `created role ...`, are logged.

Exit status: 0 when done, 1 when a statement failed, 2 on a usage error or when
PostgreSQL is unavailable.

The command runs the scripts' psql commands itself: `\set`, `\unset`, `\gset`,
`\gexec`, `\if`/`\elif`/`\else`/`\endif`, `\connect` and `\echo`. Any other
backslash command makes it stop with `unsupported psql command`. If you add one
to the scripts, add it to `PsqlScript` too.

## Quick start: Azure Database for PostgreSQL

On Azure, every login role is an Entra principal with no password, and the
administrator is a member of the server's Entra administrators group
(`grp-bdcdp-pg-admins-<env>`), not a superuser.

1. Sign in as an administrator and use a token as the password:

   ```bash
   export PGPASSWORD="$(az account get-access-token --resource-type oss-rdbms --query accessToken -o tsv)"
   ```

2. Connected to `postgres`, create each login role from its Entra identity's
   object ID: `deploy_migrations`, `middleware`, `clearinghouse` and
   `rebuild_job`, with the identities listed in
   [schema/db/README.md](../schema/db/README.md#roles-and-entra-identities). For an app registration,
   use its **service principal's** object ID (Enterprise applications in the
   Entra portal), not the app registration's own:

   ```sql
   SELECT * FROM pgaadauth_create_principal_with_oid('rebuild_job', '<object id>', 'service', false, false);
   ```

   Don't create `bdc_dp_owner`, `api_search`, `api_counting` or `api_public`.
   They aren't identities: nobody logs in as them, and the script creates them.

3. Run `bootstrap.sql` as in the plain quick start, or with the jar's
   `bootstrap` command; `PGPASSWORD` from step 1 works for both. It keeps the Entra roles as
   they are and only sets their limits, memberships and grants.

4. The pipeline runs the schema scripts as `deploy_migrations`, with its own
   token.

If you skip a role in step 2, the script creates it as an ordinary
password-less role, which can't sign in with Entra. Drop it
(`DROP ROLE name;`), create it with `pgaadauth_create_principal_with_oid`, and
run the script again.

## Prerequisites

- **psql, or the jar.** The script uses psql's `\gexec`, so it can't be run
  through a JDBC client or a GUI query window. The jar's `bootstrap` command runs
  it without psql.
- **PostgreSQL 16 or later.** The script stops with an error on older servers.
- **An administrator.** A superuser, or a role with `CREATEROLE` and `CREATEDB`
  (on Azure, a member of the Entra administrators group).
- **Connect to `postgres`.** Any database works, but `postgres` is the usual
  choice. The script stays in the database it starts in.

## What the schema scripts assume

The script provides each of these. Without them, `metadata.sql` and
`hm_index.sql` fail, or run but leave the server set up the wrong way.

| Assumption | Why | If missing |
|---|---|---|
| Roles `bdc_dp_owner`, `rebuild_job`, `api_counting`, `api_public` exist | `hm_index.sql` grants to them | `role "..." does not exist` |
| Roles `api_search`, `clearinghouse` also exist | `metadata.sql` grants to them, too | `role "..." does not exist` |
| A database named exactly `bdc_dp_hm_index` | `hm_index.sql` ends with `GRANT TEMPORARY ON DATABASE bdc_dp_hm_index` | `database "bdc_dp_hm_index" does not exist` |
| The user running the scripts acts as `bdc_dp_owner` | Both run `ALTER DEFAULT PRIVILEGES FOR ROLE bdc_dp_owner`, which needs membership | `permission denied` / `must be member of role "bdc_dp_owner"` |
| ... and creates objects **as** `bdc_dp_owner`, not just as a member | Objects belong to whoever creates them; the `SECURITY DEFINER` partition functions run as their owner | No error, but the objects belong to the login user, and the default privileges (set for `bdc_dp_owner`) don't apply to tables added later |
| The databases belong to `bdc_dp_owner` | It needs `CREATE` on the database for `CREATE SCHEMA`, and the right to grant `TEMPORARY` | `permission denied for database ...` |
| `PUBLIC` has no privileges on either database; each role has `CONNECT` only where it should | Keeps search-facing roles away from participant-level data. The scripts don't do this. | No error, but every role can connect to `bdc_dp_hm_index` |

`metadata.sql` doesn't name its own database, so `bdc_dp_metadata` is a
naming convention, not a requirement. No extensions are needed.

## What the script does

### Roles

It creates any of these that don't exist yet. Existing roles, including Entra
principals, are kept. Each time it runs, it sets the attributes, connection
limits, `statement_timeout`s and memberships below again.

| Role | Created as | Connection limit | `statement_timeout` | Connects to |
|---|---|---|---|---|
| `bdc_dp_owner` | `NOLOGIN` (also enforced on existing roles) | — | — | Owns both databases |
| `deploy_migrations` | `LOGIN`, member of `bdc_dp_owner` | — | — | Both |
| `rebuild_job` | `LOGIN` | 10 | none (runs off-peak) | Both |
| `middleware` | `LOGIN`, `NOINHERIT`; may `SET ROLE` to the three `api_*` roles | 100 (all three pools together) | — (each pool sets its own) | Both, but reads nothing until it switches role |
| `api_search` | `NOLOGIN` (also enforced on existing roles) | none | 5s, recorded only | `bdc_dp_metadata` only |
| `api_counting` | `NOLOGIN` (also enforced) | none | 30s, recorded only | Both |
| `api_public` | `NOLOGIN` (also enforced) | none | 2s, recorded only | Both (reads only `hm.public_summary` in `hm`) |
| `clearinghouse` | `LOGIN` | 5 | 10s | `bdc_dp_metadata` only |

#### How the middleware switches role

The middleware logs in as `middleware`, and each of its connection pools runs
`SET ROLE api_search`, `api_counting` or `api_public` when a connection opens.
From then on the session has exactly that role's grants.

- **Memberships:** `GRANT api_x TO middleware WITH INHERIT FALSE, SET TRUE` for
  each of the three. `SET` allows the switch; no `INHERIT` means `middleware`
  can't use their privileges without switching. Together with the role's
  `NOINHERIT` attribute, `middleware` on its own can read nothing.
- **`CONNECT`:** PostgreSQL checks `CONNECT` against the login role when the
  session starts, and `middleware` doesn't inherit it from the `api_*` roles,
  so it's granted `CONNECT` on both databases directly. The `api_*` roles keep
  their `CONNECT` grants as a record of where each belongs; `api_search` still
  never gets it on `bdc_dp_hm_index`.
- **Timeouts:** PostgreSQL applies a role's settings only at login, never on
  `SET ROLE`. The `statement_timeout` on each `api_*` role documents its pool's
  limit, but the pool must run `SET statement_timeout` itself after `SET ROLE`.
- **Connection limits** count sessions of the login role, so `middleware`'s
  100 covers all three pools; the `api_*` roles have none.
- **Upgrading:** on a server bootstrapped before this change, the script turns
  the `api_*` roles into `NOLOGIN` roles, removes their connection limits and
  adds `middleware`. Anything that still logs in as an `api_*` role stops working.

Login roles are created **without a password**. Until you set one with
`\password ROLE`, they can't log in with password authentication. Limits come
from [schema/db/README.md](../schema/db/README.md#roles-and-entra-identities). The `provisioning`
and `doc_generator` roles are future additions (see [`schema/db/future/`](../schema/db/future/README.md))
and aren't created.

If the administrator isn't a superuser, the script also runs
`GRANT bdc_dp_owner TO CURRENT_USER WITH INHERIT TRUE, SET TRUE`, unless it
already has both options. Creating a role makes its creator a member with only
the `ADMIN` option, but `CREATE DATABASE ... OWNER bdc_dp_owner` needs `SET`,
and dropping or altering the database needs `INHERIT`. `deploy_migrations` gets
the same two options.

### Databases

- Creates `bdc_dp_metadata` and `bdc_dp_hm_index` owned by `bdc_dp_owner`, with
  the server's default template, encoding and locale. If they already exist,
  their owner is changed to `bdc_dp_owner`.
- `REVOKE ALL ON DATABASE ... FROM PUBLIC` on both. This removes `CONNECT`
  and `TEMPORARY` from everyone. `hm_index.sql` then grants `TEMPORARY` on
  `bdc_dp_hm_index` to `api_counting`, for the stage 5 temporary tables.
- Grants `CONNECT` as in the table above, and revokes it on `bdc_dp_hm_index`
  from `api_search` and `clearinghouse`, in case an earlier grant gave it to
  them.

### Acting as the owner

```sql
ALTER ROLE deploy_migrations IN DATABASE bdc_dp_metadata SET role = 'bdc_dp_owner';
ALTER ROLE deploy_migrations IN DATABASE bdc_dp_hm_index SET role = 'bdc_dp_owner';
```

Every session `deploy_migrations` opens in either database starts as if it had
run `SET ROLE bdc_dp_owner`. `session_user` is `deploy_migrations` and
`current_user` is `bdc_dp_owner`. This means psql, `setup-db` and the pipeline
all create objects owned by `bdc_dp_owner` without running `SET ROLE`
themselves (`setup-db` doesn't). The setting applies only in these two
databases. In any other database, `deploy_migrations` acts as itself.
`metadata.sql` and `hm_index.sql` now also start with `SET ROLE bdc_dp_owner`,
so they work for any role allowed to switch to the owner, and fail with
`permission denied to set role "bdc_dp_owner"` for one that isn't.

### Schema `public`

Nothing to do. In each new database, schema `public` belongs to the database
owner (`bdc_dp_owner`), and `PUBLIC` can't create in it. The schema scripts
revoke it again anyway.

## Running it again

The script is safe to re-run. It creates only what's missing, grants role
memberships only when they're missing, and sets the attributes and grants again.
Re-run it after changing it, for example to change a role's limits. It doesn't
touch the schemas in the databases, and it never drops anything.

It can be started from any database, and it never switches databases, so it can
also be pasted as is into pgAdmin's PSQL Tool.

The schema scripts are **not** safe to re-run: a second run fails at
`CREATE SCHEMA` and changes nothing (see
[README-SETUP-DB.md](README-SETUP-DB.md)).

## Checking the result

As the administrator:

```sql
-- Roles, limits and timeouts
SELECT rolname, rolcanlogin, rolinherit, rolconnlimit, rolconfig
FROM pg_roles
WHERE rolname IN ('bdc_dp_owner', 'deploy_migrations', 'rebuild_job', 'middleware',
                  'api_search', 'api_counting', 'api_public', 'clearinghouse')
ORDER BY 1;

-- middleware's memberships: SET true, INHERIT false for each api_* role
SELECT r.rolname, m.inherit_option, m.set_option
FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.roleid
WHERE m.member = 'middleware'::regrole;

-- Database owners and privileges
SELECT datname, pg_get_userbyid(datdba) AS owner, datacl
FROM pg_database WHERE datname LIKE 'bdc_dp_%';

-- deploy_migrations' per-database role setting
SELECT d.datname, s.setconfig
FROM pg_db_role_setting s JOIN pg_database d ON d.oid = s.setdatabase
WHERE s.setrole = 'deploy_migrations'::regrole;
```

As `deploy_migrations`, connected to either database:

```sql
SELECT session_user, current_user;   -- deploy_migrations | bdc_dp_owner
```

After the schema scripts, every object in `hm`, `catalog` and `access` should
belong to `bdc_dp_owner`:

```sql
SELECT DISTINCT n.nspname, pg_get_userbyid(c.relowner)
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname IN ('hm', 'catalog', 'access');
```

## Starting over: `bootstrap-clean.sql` (development servers only)

`bootstrap-clean.sql` drops everything `bootstrap.sql` creates. Run
`bootstrap.sql` after it to create everything again:

```bash
psql -v ON_ERROR_STOP=1 -h HOST -U ADMIN -d postgres -f src/main/resources/db/bootstrap-clean.sql
psql -v ON_ERROR_STOP=1 -h HOST -U ADMIN -d postgres -f src/main/resources/db/bootstrap.sql
```

In pgAdmin's PSQL Tool, paste `bootstrap-clean.sql` and then `bootstrap.sql`.

It:

1. Switches to `postgres` if the session is connected to either database.
2. Drops `bdc_dp_metadata` and `bdc_dp_hm_index` with all their schemas and
   data, using `DROP DATABASE ... WITH (FORCE)`, which first ends every session
   connected to them.
3. Drops `deploy_migrations`, `rebuild_job`, `middleware`, `clearinghouse`,
   the three `api_*` roles and `bdc_dp_owner`. Dropping the databases already
   removed the grants on them and the `deploy_migrations` per-database settings.

Every step skips what doesn't exist, so it is safe to re-run, and it works on a
server where `bootstrap.sql` never ran or stopped partway through.

Dropping a login role loses its password. On Azure it also loses the Entra
mapping: `bootstrap.sql` recreates it as an ordinary role that can't sign in
with Entra. To keep the login roles (the flag also keeps the `api_*` roles), run it with `-v drop_login_roles=false`,
or enter `\set drop_login_roles false` in the PSQL Tool before pasting. Only
`bdc_dp_owner` and the databases are then dropped, and the login roles get
their memberships and grants back when `bootstrap.sql` runs.

A non-superuser administrator can drop only the roles it may administer, which
means roles it created itself. If a superuser ran
`bootstrap.sql`, run the clean script as a superuser too.

A role that can't be dropped doesn't stop the script: it stays, with a
`WARNING: Role NAME was not dropped: ...` (a `WARN` line from the jar), and the
other roles are still dropped. That happens when other databases on the server
have objects or grants that belong to it, or when this administrator may not drop
it. To drop it, run `REASSIGN OWNED BY ... TO ...` and `DROP OWNED BY ...` in each
of those databases (or switch to a superuser), then run the clean script again.
`bootstrap.sql` reuses a role that's still there.

## Troubleshooting

| Message | Cause / fix |
|---|---|
| `invalid command \gexec` | The script wasn't run with psql. Use `psql -f`, or the jar's `bootstrap` command. |
| `unsupported psql command \...` (from the jar) | A script uses a psql command the `bootstrap` command doesn't run. Run that script with psql, or add the command to `PsqlScript`. |
| `syntax error at or near "\"` at `\set ON_ERROR_STOP on` (`SQL state: 42601`) | The script was run in pgAdmin's Query Tool or another GUI, which sends psql's backslash commands to the server. Use `psql -f`, or in pgAdmin open **PSQL Tool** on the `postgres` database and run `\i /path/to/src/main/resources/db/bootstrap.sql`. |
| `permission denied to create role` | The administrator lacks `CREATEROLE`. |
| `permission denied to create database` | The administrator lacks `CREATEDB`. |
| `PostgreSQL 16 or later is required` | The server is older than 16, which isn't supported. |
| `must be able to SET ROLE "bdc_dp_owner"` (in the script) | A non-superuser administrator isn't a member of `bdc_dp_owner` with the `SET` option. The script grants this itself; if it still fails, run `GRANT bdc_dp_owner TO CURRENT_USER WITH INHERIT TRUE, SET TRUE;` and run the script again. |
| `permission denied to grant role "bdc_dp_owner"` (in `bootstrap-clean.sql`) | A non-superuser administrator is cleaning up roles that a superuser created. Run it as a superuser. |
| `password authentication failed for user "deploy_migrations"` | Login roles are created without passwords. Run `\password deploy_migrations` as the administrator. |
| `permission denied for database bdc_dp_hm_index` when a role connects | Expected for `api_search` and `clearinghouse`. For the others, run the script again. |
| Objects owned by `deploy_migrations` instead of `bdc_dp_owner` | The scripts were run in a database the `role` setting doesn't cover, or before the script ran. Check with `SELECT current_user;` in that session. |

## Tested

On PostgreSQL 16, in a throwaway container: the script was run twice, then
both schema scripts as `deploy_migrations`. The scripts ran without errors, all
objects belonged to `bdc_dp_owner`, and `hm.create_release_partitions` worked
when called by `deploy_migrations`.

On PostgreSQL 16 and 18, in throwaway containers, as a superuser and as a
non-superuser with `CREATEROLE` and `CREATEDB`: `bootstrap.sql` was run twice
and again starting from `bdc_dp_hm_index`, then the schema scripts as
`deploy_migrations`. `bootstrap-clean.sql` was run while another session was
connected to `bdc_dp_hm_index`, run repeatedly, and run with
`drop_login_roles=false`.

The jar's `bootstrap` command (`BootstrapCommandPgTest`, opt-in with
`PG_TEST_BOOTSTRAP=true`, because it drops the databases and roles), on
PostgreSQL 16 and 18. It was run twice, run with `--bootstrap.clean` while
another session was connected to `bdc_dp_hm_index`, run with
`--bootstrap.drop-login-roles=false`, and run while `rebuild_job` had a grant in
another database (it kept `rebuild_job` with a warning and dropped the other roles).
`SetupDbCommandPgTest` then runs
`setup-db` after it as `deploy_migrations`, and every object in `hm`, `catalog`
and `access` belonged to `bdc_dp_owner`. It was
also run from the command line as a non-superuser with `CREATEROLE` and
`CREATEDB`. The Azure steps haven't been tested yet.
