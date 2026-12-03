-- =====================================================================
-- Fills one release's partition of hm.participant_ordinal from the Participant objects
-- in a json_object table in the same database (as the load command writes it). The SQL
-- equivalent of the parse-participant-ordinal command, with the same results.
--
-- Settings (set in the same session first):
--   parse.release                 required: the release, e.g. 2026.10
--   parse.default_consent_group   consent group for participants without a
--                                 consent_group_id (default: none, they're an error)
--   parse.source_schema           schema of the json_object table (default dp_data)
--   parse.source_table            the json_object table (default json_object)
--
-- In bdc_dp_hm_index, as rebuild_job (which needs SELECT on the source table):
--
--   psql -v ON_ERROR_STOP=1 -d bdc_dp_hm_index -U rebuild_job \
--        -c "SET parse.release = '2026.10'" -f participant_ordinal.sql
--
-- Or in pgAdmin: run SET parse.release = '2026.10'; then this file.
--
-- It's one statement, so it's all or nothing:
--   1. Checks every participant. When one has no study, no consent group, or two copies
--      with different ones, it stops with an error listing them and changes nothing.
--   2. Creates the release's partitions that don't exist yet
--      (hm.create_release_partitions).
--   3. Deletes the release's rows and inserts the new ones. Ordinals run from 1 in
--      order of consent group, study and participant id, in byte order (COLLATE "C"),
--      so each consent group's ordinals are contiguous and a re-run numbers the same
--      data the same way. The same object loaded from several files counts once.
-- =====================================================================

-- SET parse.release = '2026.10';
-- SET parse.default_consent_group = 'N/A';
-- SET parse.source_schema = 'dp_data';
-- SET parse.source_table  = 'json_object';

DO $$
DECLARE
  the_release    text := nullif(pg_catalog.current_setting('parse.release', true), '');
  default_group  text := nullif(pg_catalog.current_setting('parse.default_consent_group', true), '');
  source         text := pg_catalog.format('%I.%I',
                     coalesce(nullif(pg_catalog.current_setting('parse.source_schema', true), ''), 'dp_data'),
                     coalesce(nullif(pg_catalog.current_setting('parse.source_table', true), ''), 'json_object'));
  -- One row per distinct Participant object; blank values are NULL. $1 is default_group.
  participants   text;
  problems       text[] := '{}';
  problem        record;
  deleted        bigint;
  written        bigint;
BEGIN
  IF the_release IS NULL THEN
    RAISE EXCEPTION 'parse.release is not set: SET parse.release = ''RELEASE'' first';
  END IF;
  IF the_release !~ '^[0-9A-Za-z][0-9A-Za-z._-]{0,30}$' THEN
    RAISE EXCEPTION 'invalid release name: % (letters, digits, ''.'', ''_'' and ''-'', up to 31, '
                    'starting with a letter or digit)', the_release;
  END IF;

  participants := pg_catalog.format($sql$
    SELECT DISTINCT
           id AS participant_id,
           nullif(btrim(data->>'member_of_research_study'), '') AS research_study_id,
           coalesce(nullif(btrim(data->>'consent_group_id'), ''), $1) AS consent_group
    FROM %s WHERE type = 'Participant'$sql$, source);

  -- 1. Check, listing up to 5 example ids per kind of problem.
  FOR problem IN EXECUTE pg_catalog.format($sql$
    WITH d AS (%s),
         conflict AS (SELECT participant_id FROM d GROUP BY participant_id HAVING count(*) > 1)
    SELECT 'no member_of_research_study' AS kind, count(*) AS n,
           (array_agg(participant_id ORDER BY participant_id COLLATE "C"))[1:5] AS examples
      FROM d WHERE research_study_id IS NULL
    UNION ALL
    SELECT 'no consent_group_id', count(*),
           (array_agg(participant_id ORDER BY participant_id COLLATE "C"))[1:5]
      FROM d WHERE consent_group IS NULL
    UNION ALL
    SELECT 'different studies or consent groups in different objects with the same id', count(*),
           (array_agg(participant_id ORDER BY participant_id COLLATE "C"))[1:5]
      FROM conflict$sql$, participants) USING default_group
  LOOP
    IF problem.n > 0 THEN
      problems := problems || pg_catalog.format('%s participants with %s (e.g. %s)',
                                                problem.n, problem.kind, array_to_string(problem.examples, ', '));
      IF problem.kind = 'no consent_group_id' AND default_group IS NULL THEN
        problems := problems || 'SET parse.default_consent_group = ''ID'' to use ID for those without one'::text;
      END IF;
    END IF;
  END LOOP;
  IF cardinality(problems) > 0 THEN
    RAISE EXCEPTION 'Stopped, nothing was written: %', array_to_string(problems, '; ');
  END IF;

  -- 2. The release's partitions.
  PERFORM hm.create_release_partitions(the_release);

  -- 3. Replace the release's rows.
  DELETE FROM hm.participant_ordinal WHERE release = the_release;
  GET DIAGNOSTICS deleted = ROW_COUNT;

  EXECUTE pg_catalog.format($sql$
    INSERT INTO hm.participant_ordinal (release, ordinal, participant_id, research_study_id, consent_group)
    SELECT $2,
           row_number() OVER (ORDER BY consent_group COLLATE "C", research_study_id COLLATE "C",
                                       participant_id COLLATE "C")::integer,
           participant_id, research_study_id, consent_group
    FROM (%s) d$sql$, participants) USING default_group, the_release;
  GET DIAGNOSTICS written = ROW_COUNT;

  RAISE NOTICE 'Filled release % of hm.participant_ordinal from %: % participants% (% rows replaced)',
    the_release, source, written,
    CASE WHEN written > 0 THEN pg_catalog.format(', ordinals 1 to %s', written) ELSE '' END, deleted;
END
$$;
