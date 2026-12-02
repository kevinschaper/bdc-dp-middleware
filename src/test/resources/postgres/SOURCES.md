# PostgreSQL integration-test contract

`hm_index.sql` and `metadata.sql` are copies of `schema/db/hm_index.sql` and
`schema/db/metadata.sql`, refreshed for the policy-defined overview
(`catalog.release` overview columns, `catalog.study.contributing`) and the
`hm.public_summary` integrity checks. Copy them again, with LF line endings, whenever those files
change, so the PostgreSQL CI job runs the current DDL.

These are test dependencies, not application migrations. bootstrap.sql creates
both databases with their actual names, loads DDL as bdc_dp_owner and creates
synthetic fixtures. roles.sql is ONLY for a disposable PostgreSQL cluster.
Production identities are provisioned separately with Entra authentication.

The middleware's dp_search_test login can SELECT only the four hm tables it
queries. It does not inherit api_counting or owner privileges. api_public can
SELECT only hm.public_summary (the fixed public table), as in the deployed
grants; the fixture leaves that table empty.
