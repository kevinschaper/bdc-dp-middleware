-- Run only against a disposable initialized HM database as a test administrator.
-- All data and partitions created by this test are rolled back.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;
SELECT hm.create_release_partitions('pr_public_summary_test');

CREATE FUNCTION pg_temp.expect_check_failure(p_sql text)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  EXECUTE p_sql;
  RAISE EXCEPTION 'Expected check_violation: %', p_sql;
EXCEPTION WHEN check_violation THEN
  NULL;
END
$$;

-- The overview row (empty filter) and filtered rows of one and two terms all carry facets: facets
-- are breakdowns of a row, not terms, so a two-term row may have them.
INSERT INTO hm.public_summary
  (release, filter_terms, total_status, total_count, listed_studies, suppressed_study_count, facets)
VALUES
  ('pr_public_summary_test', ARRAY[]::text[], 'REPORTED', 1200, ARRAY['study-2','study-1'], 0,
   '{"demographics": [{"id": "s/sex", "summarized_slot": "sex", "count_mode": "OBFUSCATED",
                       "count_status": "REPORTED", "participant_count": 1180,
                       "values": [{"id": "s/sex/F", "summarized_slot": "sex", "sex": "FEMALE", "count_mode": "OBFUSCATED",
                                   "count_status": "REPORTED", "participant_count": 610},
                                  {"id": "s/sex/M", "summarized_slot": "sex", "sex": "MALE", "count_mode": "OBFUSCATED",
                                   "count_status": "REPORTED", "participant_count": 570},
                                  {"id": "s/sex/U", "summarized_slot": "sex", "sex": "UNKNOWN", "count_mode": "OBFUSCATED",
                                   "count_status": "BELOW_MIN_COUNT"}]}],
     "participants": [{"id": "s/age", "summarized_slot": "age_at_index", "count_mode": "OBFUSCATED",
                       "count_status": "WITHHELD",
                       "values": [{"id": "s/age/40", "summarized_slot": "age_at_index", "bin_low": 40, "bin_high": 50,
                                   "bin_unit": "a", "count_mode": "OBFUSCATED", "count_status": "REPORTED",
                                   "participant_count": 300},
                                  {"id": "s/age/90", "summarized_slot": "age_at_index", "bin_low": 90, "bin_unit": "a",
                                   "count_mode": "OBFUSCATED", "count_status": "BELOW_MIN_COUNT"}]}]}'),
  ('pr_public_summary_test', ARRAY['HP:1'], 'REPORTED', 20, ARRAY['study-2','study-1'], 1,
   '{"demographics": [{"id": "s/race", "summarized_slot": "race", "count_mode": "OBFUSCATED",
                       "count_status": "WITHHELD",
                       "values": [{"id": "s/race/W", "summarized_slot": "race", "race": ["WHITE"],
                                   "count_mode": "OBFUSCATED", "count_status": "REPORTED", "participant_count": 12}]}]}'),
  ('pr_public_summary_test', ARRAY['HP:1','MONDO:1'], 'REPORTED', 15, ARRAY['study-1'], 0,
   '{"demographics": [{"id": "s/sex", "summarized_slot": "sex", "count_mode": "OBFUSCATED",
                       "count_status": "BELOW_MIN_COUNT",
                       "values": [{"id": "s/sex/F", "summarized_slot": "sex", "sex": "FEMALE",
                                   "count_mode": "OBFUSCATED", "count_status": "BELOW_MIN_COUNT"}]}]}'),
  ('pr_public_summary_test', ARRAY['HP:1','HP:2'], 'WITHHELD', NULL, ARRAY[]::text[], 2, '{}'),
  ('pr_public_summary_test', ARRAY['HP:2'], 'BELOW_MIN_COUNT', NULL, ARRAY[]::text[], 2, DEFAULT);

DO $$
BEGIN
  IF (SELECT count(*) FROM hm.public_summary WHERE release = 'pr_public_summary_test'
      AND filter_terms = ARRAY[]::text[]) <> 1 THEN
    RAISE EXCEPTION 'Overview lookup did not return exactly one row';
  END IF;
  IF (SELECT facets FROM hm.public_summary WHERE release = 'pr_public_summary_test'
      AND filter_terms = ARRAY['HP:2']) <> '{}'::jsonb THEN
    RAISE EXCEPTION 'facets did not default to empty';
  END IF;
  BEGIN
    INSERT INTO hm.public_summary VALUES
      ('pr_public_summary_test', ARRAY[]::text[], 'REPORTED', 1200, ARRAY[]::text[], 0, '{}');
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
      'INSERT INTO hm.public_summary VALUES (%L,%L::text[],%L,20,ARRAY[]::text[],0,DEFAULT)',
      'pr_public_summary_test', bad_terms, 'REPORTED'));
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
      'INSERT INTO hm.public_summary VALUES (%L,ARRAY[%L],%L,20,%L::text[],0,DEFAULT)',
      'pr_public_summary_test', 'HP:3', 'REPORTED', bad_studies));
  END LOOP;
END $$;

-- Facets that TotalsSummaryResponse would reject, or that carry what only a counting response may.
-- Each case changes one thing in a valid facets object.
DO $$
DECLARE
  base jsonb := '{"demographics": [{"id": "s/sex", "summarized_slot": "sex", "count_mode": "OBFUSCATED",
                   "count_status": "REPORTED", "participant_count": 30,
                   "values": [{"id": "s/sex/F", "summarized_slot": "sex", "sex": "FEMALE",
                               "count_mode": "OBFUSCATED", "count_status": "REPORTED", "participant_count": 18}]}]}';
  bad_facets jsonb;
BEGIN
  IF NOT hm.valid_public_facets(base) THEN
    RAISE EXCEPTION 'The base facets object is not valid';
  END IF;
  FOR bad_facets IN SELECT f FROM (VALUES
    ('[]'::jsonb),                                                                    -- not an object
    ('{"households": []}'::jsonb),                                                    -- not a SummaryFacets slot
    ('{"demographics": {}}'::jsonb),                                                  -- not an array
    (base #- '{demographics,0,values}'),                                              -- no values
    (base #- '{demographics,0,id}'),                                                  -- no id
    (base #- '{demographics,0,values,0,id}'),
    (base #- '{demographics,0,count_mode}'),                                          -- no count_mode
    (jsonb_set(base, '{demographics,0,count_mode}', '"EXACT"')),
    (base #- '{demographics,0,count_status}'),                                        -- no count_status
    (jsonb_set(base, '{demographics,0,values,0,count_status}', '"LISTED"')),          -- not a total status
    (base #- '{demographics,0,values,0,participant_count}'),                          -- REPORTED without a count
    (jsonb_set(base, '{demographics,0,values,0,count_status}', '"BELOW_MIN_COUNT"')), -- a count it says is absent
    (jsonb_set(base, '{demographics,0,values,0,count_status}', '"WITHHELD"')),
    (jsonb_set(base, '{demographics,0,participant_count}', '-1')),
    (jsonb_set(base, '{demographics,0,participant_count}', '12.5')),
    (jsonb_set(base, '{demographics,0,participant_count}', '"12"')),
    (jsonb_set(base, '{demographics,0,studies}', '[]')),                              -- per-study counts
    (jsonb_set(base, '{demographics,0,record_count}', '4')),
    (jsonb_set(base, '{demographics,0,outside_scope}', '{}')),                        -- an exact-scope split
    (base #- '{demographics,0,values,0,sex}' #- '{demographics,0,values,0,summarized_slot}'),  -- unnamed value
    (jsonb_set(base, '{demographics,0,values,0,values}', '[]'))                       -- nested values
  ) AS bad(f)
  LOOP
    PERFORM pg_temp.expect_check_failure(format(
      'INSERT INTO hm.public_summary VALUES (%L,ARRAY[%L],%L,20,ARRAY[]::text[],0,%L::jsonb)',
      'pr_public_summary_test', 'HP:3', 'REPORTED', bad_facets));
  END LOOP;
END $$;

SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'REPORTED',-1,ARRAY[]::text[],0,DEFAULT)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'REPORTED',20,ARRAY[]::text[],-1,DEFAULT)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'REPORTED',NULL,ARRAY[]::text[],0,DEFAULT)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'WITHHELD',20,ARRAY[]::text[],0,DEFAULT)$q$);
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'BELOW_MIN_COUNT',0,ARRAY[]::text[],0,DEFAULT)$q$);
-- The overview lists every contributing study, so it suppresses none.
SELECT pg_temp.expect_check_failure($q$UPDATE hm.public_summary SET suppressed_study_count = 1
  WHERE release = 'pr_public_summary_test' AND filter_terms = ARRAY[]::text[]$q$);
-- A row whose total is not reported carries no facets.
SELECT pg_temp.expect_check_failure($q$INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'WITHHELD',NULL,ARRAY[]::text[],0,
   '{"demographics": [{"id": "s/sex", "summarized_slot": "sex", "count_mode": "OBFUSCATED",
                       "count_status": "WITHHELD", "values": []}]}')$q$);

-- New release check names are accepted.
INSERT INTO hm.release_check VALUES
  ('pr_public_summary_test', 'public_facets', 0, 0, true, now()),
  ('pr_public_summary_test', 'overview_row', 1, 1, true, now());

-- The publisher must be able to execute the functions used by insert checks.
SET LOCAL ROLE rebuild_job;
INSERT INTO hm.public_summary VALUES
  ('pr_public_summary_test',ARRAY['HP:3'],'REPORTED',20,ARRAY[]::text[],0,
   '{"demographics": [{"id": "s/ethnicity", "summarized_slot": "ethnicity", "count_mode": "OBFUSCATED",
                       "count_status": "BELOW_MIN_COUNT", "values": []}]}');

SET LOCAL ROLE api_public;
DO $$
BEGIN
  IF (SELECT total_count FROM hm.public_summary WHERE release = 'pr_public_summary_test'
      AND filter_terms = ARRAY[]::text[]) IS DISTINCT FROM 1200 THEN
    RAISE EXCEPTION 'api_public could not read the published overview';
  END IF;
  IF (SELECT facets #>> '{demographics,0,values,0,participant_count}' FROM hm.public_summary
      WHERE release = 'pr_public_summary_test' AND filter_terms = ARRAY[]::text[]) IS DISTINCT FROM '610' THEN
    RAISE EXCEPTION 'api_public could not read the overview facets';
  END IF;
  BEGIN
    PERFORM ordinal FROM hm.event LIMIT 1;
    RAISE EXCEPTION 'api_public unexpectedly read participant-level events';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  BEGIN
    INSERT INTO hm.public_summary VALUES
      ('pr_public_summary_test',ARRAY['HP:4'],'REPORTED',20,ARRAY[]::text[],0,DEFAULT);
    RAISE EXCEPTION 'api_public unexpectedly wrote a summary';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $$;

SET LOCAL ROLE bdc_dp_owner;

-- Public aggregates must not contain links back to participant records, at either depth.
DO $$
DECLARE field text; base jsonb; candidate jsonb;
BEGIN
  base := '{"id":"summary:sex","count_mode":"OBFUSCATED","count_status":"WITHHELD","values":[]}';
  FOREACH field IN ARRAY ARRAY['associated_participant', 'associated_person', 'associated_visit',
      'identity', 'consents', 'index_timepoint', 'originating_site', 'associated_evidence'] LOOP
    candidate := base || jsonb_build_object(field, 'record:secret');
    IF hm.valid_public_facets(jsonb_build_object('demographics', jsonb_build_array(candidate))) THEN
      RAISE EXCEPTION 'Public facet accepted record link %', field;
    END IF;
    candidate := base || jsonb_build_object('values', jsonb_build_array(
      (base - 'values') || jsonb_build_object('sex', 'FEMALE', field, 'record:secret')));
    IF hm.valid_public_facets(jsonb_build_object('demographics', jsonb_build_array(candidate))) THEN
      RAISE EXCEPTION 'Public value accepted record link %', field;
    END IF;
  END LOOP;
END $$;

-- A parent column grant must not be bypassable via a newly created partition.
SET LOCAL ROLE api_counting;
SELECT release, ordinal, research_study_id, consent_group FROM hm.participant_ordinal LIMIT 0;
DO $$
BEGIN
  BEGIN
    PERFORM participant_id FROM hm.participant_ordinal_rpr_public_summary_test LIMIT 0;
    RAISE EXCEPTION 'api_counting can read participant identifiers through a partition';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $$;
ROLLBACK;
