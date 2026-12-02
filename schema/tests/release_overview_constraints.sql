-- Run only against a disposable initialized bdc_dp_metadata database as a test administrator.
-- Checks what catalog.release records about the overview, catalog.study.contributing, and that
-- api_public can read them. The overview's total and facets are its hm.public_summary row
-- (public_summary_constraints.sql). All data created by this test is rolled back.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;

CREATE FUNCTION pg_temp.expect_check_failure(p_sql text)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE p_sql;
  RAISE EXCEPTION 'Expected check_violation: %', p_sql;
EXCEPTION WHEN check_violation THEN
  NULL;
END
$$;

-- A loading release needs no overview values.
INSERT INTO catalog.release (release, delta_version, schema_version, kg_version, status, loaded_at)
VALUES ('pr_overview_test', 1, '0.1.0', 'kg-1', 'loading', now());

INSERT INTO catalog.study (release, research_study_id, accession, title)
VALUES ('pr_overview_test', 'study-1', 'phs000001.v1.p1', 'Study one'),
       ('pr_overview_test', 'study-2', 'phs000002.v1.p1', 'Study two');

DO $$
BEGIN
  IF (SELECT count(*) FROM catalog.study WHERE release = 'pr_overview_test' AND contributing) <> 0 THEN
    RAISE EXCEPTION 'contributing did not default to false';
  END IF;
END $$;

-- Activating without a complete overview record fails release_overview_complete.
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active'
  WHERE release = 'pr_overview_test'$q$);
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active',
  contributing_study_count = 1, overview_policy_version = 2, overview_computed_at = now()
  WHERE release = 'pr_overview_test'$q$);    -- no eligibility_fingerprint
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active',
  contributing_study_count = 1, eligibility_fingerprint = 'sha256:test', overview_computed_at = now()
  WHERE release = 'pr_overview_test'$q$);    -- no overview_policy_version
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET contributing_study_count = -1
  WHERE release = 'pr_overview_test'$q$);

-- A complete overview record activates.
UPDATE catalog.study SET contributing = true WHERE release = 'pr_overview_test' AND research_study_id = 'study-1';
UPDATE catalog.release
   SET contributing_study_count = 1, overview_policy_version = 2,
       eligibility_fingerprint = 'sha256:test', overview_computed_at = now(), status = 'active'
 WHERE release = 'pr_overview_test';

-- An active release cannot drop its overview record.
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET eligibility_fingerprint = NULL
  WHERE release = 'pr_overview_test'$q$);

-- api_public reads the overview record and contributing studies, and still writes nothing.
SET LOCAL ROLE api_public;
DO $$
BEGIN
  IF (SELECT eligibility_fingerprint FROM catalog.release WHERE release = 'pr_overview_test')
     IS DISTINCT FROM 'sha256:test' THEN
    RAISE EXCEPTION 'api_public could not read the overview record';
  END IF;
  IF (SELECT count(*) FROM catalog.study WHERE release = 'pr_overview_test' AND contributing) <> 1 THEN
    RAISE EXCEPTION 'api_public could not read contributing studies';
  END IF;
  BEGIN
    UPDATE catalog.release SET overview_policy_version = 3 WHERE release = 'pr_overview_test';
    RAISE EXCEPTION 'api_public unexpectedly changed the overview record';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  BEGIN
    PERFORM consent_group_id FROM catalog.consent_group_current LIMIT 1;
    RAISE EXCEPTION 'api_public unexpectedly read consent eligibility';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $$;
ROLLBACK;
