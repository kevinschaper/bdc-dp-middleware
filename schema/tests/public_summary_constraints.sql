-- Run only against a disposable initialized HM database as a test administrator.
-- All data and partitions created by this test are rolled back.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;
SELECT hm.create_release_partitions('pr_public_overview_test');

CREATE FUNCTION pg_temp.expect_check_failure(p_sql text)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE p_sql;
  RAISE EXCEPTION 'Expected check_violation: %', p_sql;
EXCEPTION WHEN check_violation THEN
  NULL;
END
$$;

INSERT INTO hm.public_summary
  (release, filter_terms, total_status, total_count, listed_studies, suppressed_study_count)
VALUES
  ('pr_public_overview_test', ARRAY[]::text[], 'REPORTED', 120, ARRAY['study-2','study-1'], 1),
  ('pr_public_overview_test', ARRAY['HP:1'], 'REPORTED', 20, ARRAY['study-1'], 0),
  ('pr_public_overview_test', ARRAY['HP:1','MONDO:1'], 'WITHHELD', NULL, ARRAY[]::text[], 2),
  ('pr_public_overview_test', ARRAY['HP:2'], 'BELOW_MIN_COUNT', NULL, ARRAY[]::text[], 2);

DO $$
BEGIN
  IF (SELECT count(*) FROM hm.public_summary WHERE release='pr_public_overview_test'
      AND filter_terms=ARRAY[]::text[]) <> 1 THEN
    RAISE EXCEPTION 'Overview lookup did not return exactly one row';
  END IF;
  BEGIN
    INSERT INTO hm.public_summary VALUES
      ('pr_public_overview_test', ARRAY[]::text[], 'REPORTED', 120, ARRAY[]::text[], 0);
    RAISE EXCEPTION 'Duplicate overview key was accepted';
  EXCEPTION WHEN unique_violation THEN NULL;
  END;
END $$;

DO $$
DECLARE bad_terms text[];
BEGIN
  -- Arrays need not all have equal dimensions, so test them from VALUES.
  FOR bad_terms IN SELECT a FROM (VALUES
    (ARRAY['MONDO:1','HP:1']), (ARRAY['HP:1','HP:1']),
    (ARRAY['HP:1',NULL]), (ARRAY['']), (ARRAY[' HP:1']), (ARRAY['HP:1 ']),
    (ARRAY['HP:1','HP:2','HP:3']), (ARRAY[['HP:1','HP:2']]),
    ('[0:0]={HP:1}'::text[])
  ) AS bad(a)
  LOOP
    PERFORM pg_temp.expect_check_failure(format(
      'INSERT INTO hm.public_summary VALUES (%L,%L::text[],%L,20,ARRAY[]::text[],0)',
      'pr_public_overview_test', bad_terms, 'REPORTED'));
  END LOOP;
END $$;

DO $$
DECLARE bad_studies text[];
BEGIN
  FOR bad_studies IN SELECT a FROM (VALUES
    (ARRAY['study-1','study-1']), (ARRAY['study-1',NULL]), (ARRAY['']),
    (ARRAY[' study-1']), (ARRAY[['study-1','study-2']]),
    ('[0:0]={study-1}'::text[])
  ) AS bad(a)
  LOOP
    PERFORM pg_temp.expect_check_failure(format(
      'INSERT INTO hm.public_summary VALUES (%L,ARRAY[%L],%L,20,%L::text[],0)',
      'pr_public_overview_test', 'HP:3', 'REPORTED', bad_studies));
  END LOOP;
END $$;

SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_overview_test',ARRAY['HP:3'],'REPORTED',-1,ARRAY[]::text[],0)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_overview_test',ARRAY['HP:3'],'REPORTED',20,ARRAY[]::text[],-1)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_overview_test',ARRAY['HP:3'],'REPORTED',NULL,ARRAY[]::text[],0)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_overview_test',ARRAY['HP:3'],'WITHHELD',20,ARRAY[]::text[],0)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_overview_test',ARRAY['HP:3'],'BELOW_MIN_COUNT',0,ARRAY[]::text[],0)$q$);

-- The publisher must be able to execute the functions used by insert checks.
SET LOCAL ROLE rebuild_job;
INSERT INTO hm.public_summary VALUES
  ('pr_public_overview_test',ARRAY['HP:3'],'REPORTED',20,ARRAY[]::text[],0);

SET LOCAL ROLE api_public;
DO $$
BEGIN
  IF (SELECT total_count FROM hm.public_summary WHERE release='pr_public_overview_test'
      AND filter_terms=ARRAY[]::text[]) IS DISTINCT FROM 120 THEN
    RAISE EXCEPTION 'api_public could not read the published overview';
  END IF;
  BEGIN
    PERFORM ordinal FROM hm.event LIMIT 1;
    RAISE EXCEPTION 'api_public unexpectedly read participant-level events';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  BEGIN
    INSERT INTO hm.public_summary VALUES
      ('pr_public_overview_test',ARRAY['HP:4'],'REPORTED',20,ARRAY[]::text[],0);
    RAISE EXCEPTION 'api_public unexpectedly wrote a summary';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $$;
ROLLBACK;
