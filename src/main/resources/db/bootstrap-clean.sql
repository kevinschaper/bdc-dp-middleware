-- =====================================================================
-- Server teardown: drops everything bootstrap.sql creates. Run bootstrap.sql afterwards
-- to create it again. DEVELOPMENT AND TEST SERVERS ONLY: it drops bdc_dp_metadata and
-- bdc_dp_hm_index with all their data, ends every session connected to them, and drops
-- the roles.
--
--   psql -v ON_ERROR_STOP=1 -h HOST -U ADMIN -d postgres -f schema/db/bootstrap-clean.sql
--   psql -v ON_ERROR_STOP=1 -h HOST -U ADMIN -d postgres -f schema/db/bootstrap.sql
--
-- Or paste it into pgAdmin's PSQL Tool, then paste bootstrap.sql.
--
-- Same administrator and requirements as bootstrap.sql (psql, PostgreSQL 16+). Safe to
-- re-run, and works on a server where bootstrap.sql never ran or only partly ran.
--
-- Login roles are dropped too, which loses their passwords (and, on Azure, their Entra
-- mapping: a role recreated by bootstrap.sql is an ordinary role that can't sign in with
-- Entra). To keep the login roles and drop only bdc_dp_owner and the databases, run with
--   -v drop_login_roles=false
-- or, before pasting, enter: \set drop_login_roles false
--
-- If another database on the server holds objects or grants of these roles, DROP ROLE
-- fails; run REASSIGN OWNED BY / DROP OWNED BY in that database first.
-- =====================================================================

\set ON_ERROR_STOP on

\if :{?drop_login_roles}
\else
\set drop_login_roles true
\endif

-- PostgreSQL 16 or later: the membership checks below use the SET and INHERIT options
-- that 16 introduced.
DO $$
BEGIN
  IF pg_catalog.current_setting('server_version_num')::int < 160000 THEN
    RAISE EXCEPTION 'PostgreSQL 16 or later is required; this server is %',
      pg_catalog.current_setting('server_version');
  END IF;
END
$$;

-- Can't drop the database this session is connected to.
SELECT current_database() IN ('bdc_dp_metadata', 'bdc_dp_hm_index') AS bootstrap_in_target \gset
\if :bootstrap_in_target
\connect postgres
\endif

-- ---------------------------------------------------------------------
-- Databases. A non-superuser administrator must be a member of the owner to drop them.
-- ---------------------------------------------------------------------
SELECT 'GRANT bdc_dp_owner TO CURRENT_USER WITH INHERIT TRUE, SET TRUE'
WHERE EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = 'bdc_dp_owner')
  AND NOT (SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = CURRENT_USER)
  AND NOT (pg_catalog.pg_has_role(CURRENT_USER, 'bdc_dp_owner', 'USAGE')
       AND pg_catalog.pg_has_role(CURRENT_USER, 'bdc_dp_owner', 'SET'))  -- see bootstrap.sql
\gexec

-- WITH (FORCE) ends the sessions connected to them first.
DROP DATABASE IF EXISTS bdc_dp_metadata WITH (FORCE);
DROP DATABASE IF EXISTS bdc_dp_hm_index WITH (FORCE);

-- ---------------------------------------------------------------------
-- Roles. Dropping the databases already removed the objects, the database grants and
-- deploy_migrations' per-database settings; dropping a role removes its memberships.
-- ---------------------------------------------------------------------
\if :drop_login_roles
DROP ROLE IF EXISTS deploy_migrations, rebuild_job, api_search, api_counting,
                    api_public, clearinghouse;
\endif
DROP ROLE IF EXISTS bdc_dp_owner;
