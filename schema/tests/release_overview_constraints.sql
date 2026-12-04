-- Run only against a disposable initialized bdc_dp_metadata database as a test administrator.
-- Checks what catalog.release records about the overview, discovery_count_eligible in
-- catalog.consent_group_current, and what api_public can read. The overview's total, studies and
-- facets are its hm.public_summary row (public_summary_constraints.sql). All data created by this
-- test is rolled back.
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

-- A loading release needs no overview record.
INSERT INTO catalog.release (release, manifest_sha256, created_on, delta_version, schema_version,
                             data_model_version, varlib_version, varlib_source, kg_version, kg_source,
                             status, loaded_at)
VALUES ('pr_overview_test', repeat('0', 64), now(), 1, '0.1.0',
        'bdchm-1', 'varlib-1', 'portal', 'kg-1', 'dmc', 'loading', now());

-- Component sources are 'dmc' or 'portal', and the manifest digest is lowercase hex SHA-256.
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET varlib_source = 'other'
  WHERE release = 'pr_overview_test'$q$);
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET kg_source = 'other'
  WHERE release = 'pr_overview_test'$q$);
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET manifest_sha256 = 'sha256:abc'
  WHERE release = 'pr_overview_test'$q$);

-- Activating without a complete overview record fails release_overview_complete.
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active'
  WHERE release = 'pr_overview_test'$q$);
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active',
  overview_policy_version = 2, overview_computed_at = now()
  WHERE release = 'pr_overview_test'$q$);    -- no eligibility_fingerprint
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active',
  eligibility_fingerprint = 'sha256:test', overview_computed_at = now()
  WHERE release = 'pr_overview_test'$q$);    -- no overview_policy_version
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET status = 'active',
  overview_policy_version = 2, eligibility_fingerprint = 'sha256:test'
  WHERE release = 'pr_overview_test'$q$);    -- no overview_computed_at

-- A complete overview record activates, and an active release cannot drop it.
UPDATE catalog.release
   SET overview_policy_version = 2, eligibility_fingerprint = 'sha256:test', overview_computed_at = now(),
       status = 'active'
 WHERE release = 'pr_overview_test';
SELECT pg_temp.expect_check_failure($q$UPDATE catalog.release SET eligibility_fingerprint = NULL
  WHERE release = 'pr_overview_test'$q$);

-- discovery_count_eligible is a required decision, shown by the current view only while the
-- decision was made against the current consent meaning.
INSERT INTO catalog.consent_group
  (consent_group_id, version, study_accession, dbgap_abbreviation, primary_data_use, source_consent_text,
   curated_by, reviewed_by, curated_on)
VALUES ('phs000001.c1', 1, 'phs000001', 'GRU', 'GRU', 'General research use', 'curator', 'reviewer', current_date);
DO $$
BEGIN
  INSERT INTO catalog.consent_group_eligibility
    (consent_group_id, version, consent_group_version, exact_count_eligible, sharing_eligible,
     eligibility_approved_by, approved_on)
  VALUES ('phs000001.c1', 1, 1, true, false, 'committee', current_date);
  RAISE EXCEPTION 'An eligibility decision without discovery_count_eligible was accepted';
EXCEPTION WHEN not_null_violation THEN NULL;
END $$;
INSERT INTO catalog.consent_group_eligibility
  (consent_group_id, version, consent_group_version, discovery_count_eligible, exact_count_eligible,
   sharing_eligible, eligibility_approved_by, approved_on)
VALUES ('phs000001.c1', 1, 1, true, true, false, 'committee', current_date);
DO $$
BEGIN
  IF NOT (SELECT discovery_count_eligible FROM catalog.consent_group_current
          WHERE consent_group_id = 'phs000001.c1') THEN
    RAISE EXCEPTION 'The current view did not show discovery_count_eligible';
  END IF;
END $$;
INSERT INTO catalog.consent_group
  (consent_group_id, version, study_accession, dbgap_abbreviation, primary_data_use, source_consent_text,
   curated_by, reviewed_by, curated_on)
VALUES ('phs000001.c1', 2, 'phs000001', 'GRU', 'GRU', 'General research use, revised', 'curator', 'reviewer',
        current_date);
DO $$
BEGIN
  IF (SELECT discovery_count_eligible FROM catalog.consent_group_current
      WHERE consent_group_id = 'phs000001.c1') THEN
    RAISE EXCEPTION 'A decision made against an older consent meaning still allowed discovery counts';
  END IF;
END $$;

-- api_public reads the overview record, and nothing about consent eligibility.
SET LOCAL ROLE api_public;
DO $$
BEGIN
  IF (SELECT eligibility_fingerprint FROM catalog.release WHERE release = 'pr_overview_test')
     IS DISTINCT FROM 'sha256:test' THEN
    RAISE EXCEPTION 'api_public could not read the overview record';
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
