-- =====================================================================
-- Fills one release's partition of hm.participant_attribute from the objects in a
-- json_object table in the same database (as the load command writes it): one row per
-- participant in hm.participant_ordinal for the release, per ParticipantAttribute in
-- schema/db/hm_index.yaml. Values are copied as they are, without recoding.
--
-- Run participant_ordinal.sql for the release first: rows are keyed by ordinal, which is
-- looked up from hm.participant_ordinal by participant id in the same INSERT ... SELECT
-- (no temporary table, which rebuild_job couldn't create anyway).
--
-- Settings (set in the same session first):
--   parse.release          required: the release, e.g. 2026.10
--   parse.source_schema    schema of the json_object table (default dp_data)
--   parse.source_table     the json_object table (default json_object)
--
-- In bdc_dp_hm_index, as rebuild_job (which needs SELECT on the source table):
--
--   psql -v ON_ERROR_STOP=1 -d bdc_dp_hm_index -U rebuild_job \
--        -c "SET parse.release = '2026.10'" -f participant_attribute.sql
--
-- Or in pgAdmin: run SET parse.release = '2026.10'; then this file.
--
-- It's one statement, so it's all or nothing. It creates the release's partitions that
-- don't exist yet, deletes the release's rows, and inserts one row per participant:
--
--   sex, ethnicity        From the participant's Demography records: the value when all
--                         their non-blank values agree, else NULL (counted in a NOTICE;
--                         the demography_conflict release check reports it too).
--   race                  The union of the race values of those records, sorted in byte
--                         order; NULL when there are none.
--   age_at_index_days     Participant.age_at_index; NULL when missing, not a whole number
--                         in integer range, or different in different copies (counted).
--   baseline_visit_id,    The participant's Visit whose name is hm.study_baseline's
--   age_at_baseline_days  baseline_visit_name for their study in the release, and its
--                         age_at_visit_start. With several such visits, the earliest is
--                         used (counted). NULL when the study has no hm.study_baseline row
--                         or the participant has no such visit.
--
-- A participant with no Demography records gets NULL sex, ethnicity and race.
-- Demography records are skipped, with a WARNING giving the count and up to 5 example
-- ids, when they have no associated_participant, one that isn't in the release's
-- hm.participant_ordinal, an object or list where one value belongs (sex, ethnicity), a
-- race that isn't a value or a list of values, or different content in copies loaded
-- from several files. Identical copies count once.
-- =====================================================================

-- SET parse.release = '2026.10';

DO $$
DECLARE
  the_release  text := nullif(pg_catalog.current_setting('parse.release', true), '');
  source       text := pg_catalog.format('%I.%I',
                   coalesce(nullif(pg_catalog.current_setting('parse.source_schema', true), ''), 'dp_data'),
                   coalesce(nullif(pg_catalog.current_setting('parse.source_table', true), ''), 'json_object'));
  deleted      bigint;
  written      bigint := 0;
  line         record;
BEGIN
  IF the_release IS NULL THEN
    RAISE EXCEPTION 'parse.release is not set: SET parse.release = ''RELEASE'' first';
  END IF;
  IF the_release !~ '^[0-9A-Za-z][0-9A-Za-z._-]{0,30}$' THEN
    RAISE EXCEPTION 'invalid release name: % (letters, digits, ''.'', ''_'' and ''-'', up to 31, '
                    'starting with a letter or digit)', the_release;
  END IF;

  PERFORM hm.create_release_partitions(the_release);

  IF NOT EXISTS (SELECT 1 FROM hm.participant_ordinal WHERE release = the_release) THEN
    RAISE EXCEPTION 'Stopped, nothing was written: release % has no participants in hm.participant_ordinal; '
                    'run participant_ordinal.sql first', the_release;
  END IF;

  DELETE FROM hm.participant_attribute WHERE release = the_release;
  GET DIAGNOSTICS deleted = ROW_COUNT;

  -- One statement: classify the source records, aggregate them per participant, insert,
  -- and return the log lines (kind 'skipped' or 'noted', a count and example ids).
  FOR line IN EXECUTE pg_catalog.format($sql$
    WITH
    po AS (
      SELECT ordinal, participant_id, research_study_id
      FROM hm.participant_ordinal WHERE release = $1
    ),

    -- Demography: distinct objects, each with its participant's ordinal and its first problem.
    demo_raw AS (SELECT DISTINCT id, data FROM %1$s WHERE type = 'Demography'),
    demo AS (
      SELECT r.id, r.data, po.ordinal,
             CASE
               WHEN count(*) OVER (PARTITION BY r.id) > 1
                 THEN 'with different content in different objects with the same id'
               WHEN nullif(btrim(r.data->>'associated_participant'), '') IS NULL
                 THEN 'with no associated_participant'
               WHEN po.ordinal IS NULL
                 THEN 'with an associated_participant not in hm.participant_ordinal for the release'
               WHEN jsonb_typeof(r.data->'sex') IN ('object', 'array')
                 THEN 'with a bad sex (not a single value)'
               WHEN jsonb_typeof(r.data->'ethnicity') IN ('object', 'array')
                 THEN 'with a bad ethnicity (not a single value)'
               WHEN jsonb_typeof(r.data->'race') = 'object'
                 OR (jsonb_typeof(r.data->'race') = 'array'
                     AND EXISTS (SELECT 1 FROM jsonb_array_elements(r.data->'race') e
                                 WHERE jsonb_typeof(e) IN ('object', 'array')))
                 THEN 'with a bad race (not a value or a list of values)'
             END AS problem
      FROM demo_raw r
      LEFT JOIN po ON po.participant_id = btrim(r.data->>'associated_participant')
    ),
    demo_ok AS (
      SELECT ordinal, id,
             nullif(btrim(data->>'sex'), '') AS sex,
             nullif(btrim(data->>'ethnicity'), '') AS ethnicity,
             CASE jsonb_typeof(data->'race') WHEN 'array' THEN data->'race'
                                             ELSE jsonb_build_array(data->'race') END AS races
      FROM demo WHERE problem IS NULL
    ),
    demography AS (
      SELECT ordinal,
             CASE WHEN count(DISTINCT sex) = 1 THEN min(sex) END AS sex,
             CASE WHEN count(DISTINCT ethnicity) = 1 THEN min(ethnicity) END AS ethnicity,
             count(DISTINCT sex) > 1 OR count(DISTINCT ethnicity) > 1 AS disagree
      FROM demo_ok GROUP BY ordinal
    ),
    race AS (
      SELECT d.ordinal, array_agg(DISTINCT r.value ORDER BY r.value) AS race
      FROM demo_ok d
      CROSS JOIN LATERAL (SELECT nullif(btrim(v), '') COLLATE "C" AS value
                          FROM jsonb_array_elements_text(d.races) v) r
      WHERE r.value IS NOT NULL
      GROUP BY d.ordinal
    ),

    -- Participant.age_at_index: whole numbers in integer range; copies must agree.
    participant AS (
      SELECT po.ordinal,
             CASE WHEN jsonb_typeof(p.data->'age_at_index') = 'number'
                   AND (p.data->>'age_at_index')::numeric = trunc((p.data->>'age_at_index')::numeric)
                   AND (p.data->>'age_at_index')::numeric BETWEEN -2147483648 AND 2147483647
                  THEN (p.data->>'age_at_index')::numeric::integer END AS age,
             coalesce(jsonb_typeof(p.data->'age_at_index'), 'null') <> 'null' AS has_age
      FROM (SELECT DISTINCT id, data FROM %1$s WHERE type = 'Participant') p
      JOIN po ON po.participant_id = p.id
    ),
    index_age AS (
      SELECT ordinal,
             CASE WHEN count(DISTINCT age) = 1 AND bool_and(age IS NOT NULL OR NOT has_age) THEN min(age) END AS age,
             bool_or(has_age AND age IS NULL) AS bad,
             count(DISTINCT age) > 1 AS differ
      FROM participant GROUP BY ordinal
    ),

    -- Baseline: the participant's visits named by hm.study_baseline for their study.
    baseline_visit AS (
      SELECT po.ordinal, v.id,
             CASE WHEN jsonb_typeof(v.data->'age_at_visit_start') = 'number'
                   AND (v.data->>'age_at_visit_start')::numeric = trunc((v.data->>'age_at_visit_start')::numeric)
                   AND (v.data->>'age_at_visit_start')::numeric BETWEEN -2147483648 AND 2147483647
                  THEN (v.data->>'age_at_visit_start')::numeric::integer END AS age
      FROM (SELECT DISTINCT id, data FROM %1$s WHERE type = 'Visit') v
      JOIN po ON po.participant_id = btrim(v.data->>'associated_participant')
      JOIN hm.study_baseline sb ON sb.release = $1 AND sb.research_study_id = po.research_study_id
                               AND sb.baseline_visit_name = btrim(v.data->>'name')
    ),
    baseline AS (
      SELECT DISTINCT ON (ordinal) ordinal, id, age, count(*) OVER (PARTITION BY ordinal) AS visits
      FROM baseline_visit
      ORDER BY ordinal, age NULLS LAST, id COLLATE "C"
    ),

    written AS (
      INSERT INTO hm.participant_attribute
        (release, ordinal, sex, ethnicity, race, age_at_index_days, baseline_visit_id, age_at_baseline_days)
      SELECT $1, po.ordinal, d.sex, d.ethnicity, r.race, a.age, b.id, b.age
      FROM po
      LEFT JOIN demography d USING (ordinal)
      LEFT JOIN race r USING (ordinal)
      LEFT JOIN index_age a USING (ordinal)
      LEFT JOIN baseline b USING (ordinal)
      RETURNING ordinal
    ),

    notes AS (
      SELECT DISTINCT 'skipped' AS kind, 'Demography records ' || problem AS what, id AS example  -- copies once
      FROM demo WHERE problem IS NOT NULL
      UNION ALL
      SELECT 'noted', 'participants whose Demography records disagree on sex or ethnicity (written as NULL)',
             po.participant_id FROM demography JOIN po USING (ordinal) WHERE disagree
      UNION ALL
      SELECT 'noted', 'participants with a bad age_at_index (written as NULL)',
             po.participant_id FROM index_age JOIN po USING (ordinal) WHERE bad
      UNION ALL
      SELECT 'noted', 'participants with different age_at_index in different copies (written as NULL)',
             po.participant_id FROM index_age JOIN po USING (ordinal) WHERE differ AND NOT bad
      UNION ALL
      SELECT 'noted', 'participants with several baseline visits (the earliest written)',
             po.participant_id FROM baseline JOIN po USING (ordinal) WHERE visits > 1
    )
    SELECT kind, what, count(*) AS n,
           (array_agg(example ORDER BY example COLLATE "C"))[1:5] AS examples
    FROM notes GROUP BY kind, what
    UNION ALL
    SELECT 'written', NULL, (SELECT count(*) FROM written), NULL
    $sql$, source) USING the_release
  LOOP
    IF line.kind = 'written' THEN
      written := line.n;
    ELSIF line.kind = 'skipped' THEN
      RAISE WARNING 'Skipped % % (e.g. %)', line.n, line.what, array_to_string(line.examples, ', ');
    ELSE
      RAISE NOTICE '% % (e.g. %)', line.n, line.what, array_to_string(line.examples, ', ');
    END IF;
  END LOOP;

  RAISE NOTICE 'Filled release % of hm.participant_attribute from %: % participants (% rows replaced)',
    the_release, source, written, deleted;
END
$$;
