-- Apply after 001/002 to existing bdc_dp_hm_index databases. Rejects existing
-- public rows containing record links; rebuild those rows before retrying.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5min';
ALTER DEFAULT PRIVILEGES FOR ROLE bdc_dp_owner IN SCHEMA hm
  REVOKE SELECT ON TABLES FROM api_counting;
-- Remove grants left on existing children by the former default privileges.
DO $$
DECLARE child regclass;
BEGIN
  FOR child IN SELECT relid FROM pg_partition_tree('hm.participant_ordinal'::regclass)
               WHERE level > 0 LOOP
    EXECUTE format('REVOKE ALL ON TABLE %s FROM api_counting', child);
  END LOOP;
END
$$;

CREATE OR REPLACE FUNCTION hm.valid_public_count(p_entry jsonb)
RETURNS boolean
LANGUAGE sql IMMUTABLE
SET search_path = pg_catalog
AS $$
  SELECT jsonb_typeof(p_entry) = 'object'
    AND NOT (p_entry ?| ARRAY['studies', 'record_count', 'records', 'outside_scope',
                            'associated_participant', 'associated_person', 'associated_visit', 'identity',
                            'consents', 'index_timepoint', 'originating_site', 'associated_evidence'])
    AND jsonb_typeof(p_entry -> 'id') IS NOT DISTINCT FROM 'string'
    AND btrim(coalesce(p_entry ->> 'id', '')) <> ''
    AND p_entry ->> 'count_mode' IS NOT DISTINCT FROM 'OBFUSCATED'
    AND CASE p_entry ->> 'count_status'
          WHEN 'REPORTED' THEN
            jsonb_typeof(p_entry -> 'participant_count') IS NOT DISTINCT FROM 'number'
            AND CASE WHEN jsonb_typeof(p_entry -> 'participant_count') = 'number'
                     THEN (p_entry ->> 'participant_count')::numeric >= 0
                          AND (p_entry ->> 'participant_count')::numeric
                              = trunc((p_entry ->> 'participant_count')::numeric)
                     ELSE false END
          WHEN 'BELOW_MIN_COUNT' THEN NOT p_entry ? 'participant_count'
          WHEN 'WITHHELD' THEN NOT p_entry ? 'participant_count'
          ELSE false
        END
$$;
REVOKE ALL ON FUNCTION hm.valid_public_count(jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION hm.valid_public_count(jsonb) TO rebuild_job;


-- Recheck existing rows after changing an immutable CHECK helper.
ALTER TABLE hm.public_summary
  DROP CONSTRAINT public_summary_facets_valid,
  ADD CONSTRAINT public_summary_facets_valid CHECK (hm.valid_public_facets(facets));
COMMIT;
