# `deploy_migrations` vs `rebuild_job`

`deploy_migrations` changes the database structure. `rebuild_job` loads the data. The
grants in [`bootstrap.sql`](../src/main/resources/db/bootstrap.sql),
[`metadata.sql`](../schema/db/metadata.sql) and [`hm_index.sql`](../schema/db/hm_index.sql)
enforce that split, so neither can do the other's job. For all the roles, see
[schema/db/README.md](../schema/db/README.md#roles-and-entra-identities) and
[README-bootstrap.md](README-bootstrap.md).

## `deploy_migrations`: changes the schema

- **Who runs it:** the CI/CD pipeline (Jenkins). It's an app registration on Azure.
- **What it can do:** act as the owner, and nothing beyond that.
  - `bootstrap.sql` grants it `bdc_dp_owner` (`WITH INHERIT TRUE, SET TRUE`).
  - In both databases, every session it opens starts as `bdc_dp_owner`
    (`ALTER ROLE deploy_migrations IN DATABASE ... SET role = 'bdc_dp_owner'`).
  - So it can create, alter and drop schemas, tables, functions and views, and set
    grants. Everything it creates belongs to `bdc_dp_owner`, not to itself.
- **Use it for:**
  - running `metadata.sql` and `hm_index.sql`, or the `setup-db` command;
  - running future migrations;
  - re-running the grant sections after a schema change.
- **What it can't do:** create roles or databases. That's deliberate: the pipeline's
  identity must not be able to create roles, so `bootstrap.sql` is run by hand by an
  administrator.
- **What it's not for:** as the owner it could read and write the data. Nothing stops
  it, but loading data isn't its job.

## `rebuild_job`: loads each release's data

- **Who runs it:** the Databricks rebuild job, using a managed identity on Azure.
- **What it can do:**
  - **`hm`:** `SELECT, INSERT, UPDATE, DELETE` on every table, including future ones
    (default privileges). The exception is `hm.release_check`, where `DELETE` is
    revoked, so it can record checks but never erase that history.
  - **`catalog`:** the same rights on every table.
  - **Partition functions:** `EXECUTE` on `hm.create_release_partitions` and
    `hm.retire_release_partitions`. These are `SECURITY DEFINER` functions, so it can
    add and drop release partitions without owning anything.
  - **Validation functions:** `EXECUTE` on the three `hm.valid_public_*` functions that
    `hm.public_summary`'s checks use.
  - **Limits:** a connection limit of 10, and no statement timeout, since it runs
    off-peak.
- **Use it for:** the release steps in
  [schema/db/README.md](../schema/db/README.md#releases).
  1. Create the release's partitions.
  2. Load `hm`. This is what the `src/main/resources/db/parse/*.sql` files and the
     `parse-*` commands do, which is why they default to `rebuild_job`.
  3. Build `hm.public_summary` and copy it into `catalog.term_availability`.
  4. Write `hm.release_check`.
  5. Activate the release in `catalog.release`, and later retire it.
- **What it can't do:**
  - create or alter tables, or change grants;
  - delete release-check history;
  - read the `access` schema (accounts, entitlements, the query ledger), because it has
    no grants there.
  - It also has no `TEMPORARY` privilege on `bdc_dp_hm_index`. That's why the parse
    SQL files use a single `WITH ... INSERT` statement instead of temporary tables.

## Which one to use

If something changes what the tables look like, run it as `deploy_migrations`. If it
changes what's in them for a release, run it as `rebuild_job`.

## Reading the loaded source data

`rebuild_job` can't read the source table that `load` fills (`dp_data.json_object` by
default) until it's granted access. The schema scripts don't include these grants.
Either `deploy_migrations` or an administrator can run them:

```sql
GRANT USAGE ON SCHEMA dp_data TO rebuild_job;
GRANT SELECT ON dp_data.json_object TO rebuild_job;
```
