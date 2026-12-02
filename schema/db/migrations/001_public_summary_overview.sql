-- Connect to bdc_dp_hm_index as the approved migration identity.
-- Upgrades hm.public_summary for the policy-defined overview and facets: an empty filter_terms
-- array is the overview row, and facets holds each row's facets in the response's class-first
-- shape. Adds integrity checks on keys, study lists and counts, and the release checks
-- public_facets and overview_row. No rows are changed, inserted or published; existing rows get
-- empty facets. Existing invalid rows abort the transaction.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5min';

-- Validate public keys without sorting, trimming, or otherwise repairing them.
-- C collation gives deterministic byte ordering for published CURIE arrays.
CREATE FUNCTION hm.valid_public_identifiers(p_values text[], p_sorted boolean)
RETURNS boolean
LANGUAGE sql IMMUTABLE
SET search_path = pg_catalog
AS $$
  SELECT p_values IS NOT NULL AND p_sorted IS NOT NULL AND
    CASE
      WHEN cardinality(p_values) = 0 THEN true
      WHEN array_ndims(p_values) <> 1 OR array_lower(p_values, 1) <> 1 THEN false
      ELSE
        NOT EXISTS (SELECT 1 FROM unnest(p_values) AS v(id)
                    WHERE id IS NULL OR btrim(id) = '' OR id <> btrim(id))
        AND cardinality(p_values) = (SELECT count(DISTINCT id COLLATE "C") FROM unnest(p_values) AS v(id))
        AND (NOT p_sorted OR p_values = ARRAY(
          SELECT id FROM unnest(p_values) AS v(id) ORDER BY id COLLATE "C"))
    END
$$;
REVOKE ALL ON FUNCTION hm.valid_public_identifiers(text[], boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION hm.valid_public_identifiers(text[], boolean) TO rebuild_job;

-- One facet entry or value as TotalsSummaryResponse (schema/summary-profiles.yaml) requires it: a
-- summary id, count_mode OBFUSCATED, and a count_status that says whether participant_count is
-- there (REPORTED) or why not (BELOW_MIN_COUNT, WITHHELD); nothing only a counting response carries.
CREATE FUNCTION hm.valid_public_count(p_entry jsonb)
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

-- The shape of public_summary.facets: an object keyed by the response's SummaryFacets slots,
-- each an array of facet entries with values. Which facets and values a row may carry depends on
-- the policy and the pinned data model, so the public_facets release check verifies those.
CREATE FUNCTION hm.valid_public_facets(p_facets jsonb)
RETURNS boolean
LANGUAGE plpgsql IMMUTABLE
SET search_path = pg_catalog
AS $$
DECLARE
  facet_class text;
  entries     jsonb;
  entry       jsonb;
  val         jsonb;
BEGIN
  IF p_facets IS NULL OR jsonb_typeof(p_facets) <> 'object' THEN
    RETURN false;
  END IF;
  FOR facet_class, entries IN SELECT key, value FROM jsonb_each(p_facets) LOOP
    IF facet_class NOT IN ('participants', 'demographics', 'conditions', 'procedures',
                           'drug_exposures', 'measurements')
       OR jsonb_typeof(entries) <> 'array' THEN
      RETURN false;
    END IF;
    FOR entry IN SELECT value FROM jsonb_array_elements(entries) LOOP
      IF NOT hm.valid_public_count(entry)
         OR jsonb_typeof(entry -> 'values') IS DISTINCT FROM 'array' THEN
        RETURN false;
      END IF;
      FOR val IN SELECT value FROM jsonb_array_elements(entry -> 'values') LOOP
        IF NOT hm.valid_public_count(val) THEN
          RETURN false;
        END IF;
        -- A value names what it counts (a slot value or bin bounds) and does not nest further.
        IF val ? 'values'
           OR (val - ARRAY['id', 'summarized_slot', 'participant_count', 'count_mode', 'count_status']) = '{}'::jsonb THEN
          RETURN false;
        END IF;
      END LOOP;
    END LOOP;
  END LOOP;
  RETURN true;
END
$$;
REVOKE ALL ON FUNCTION hm.valid_public_facets(jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION hm.valid_public_facets(jsonb) TO rebuild_job;

ALTER TABLE hm.public_summary
  ADD COLUMN facets jsonb NOT NULL DEFAULT '{}',
  DROP CONSTRAINT public_summary_filter_terms_check,
  ADD CONSTRAINT public_summary_filter_terms_check CHECK (cardinality(filter_terms) BETWEEN 0 AND 2),
  ADD CONSTRAINT public_summary_filter_terms_canonical CHECK (hm.valid_public_identifiers(filter_terms, true)),
  ADD CONSTRAINT public_summary_listed_studies_valid CHECK (hm.valid_public_identifiers(listed_studies, false)),
  ADD CONSTRAINT public_summary_total_nonnegative CHECK (total_count >= 0),
  ADD CONSTRAINT public_summary_suppressed_nonnegative CHECK (suppressed_study_count >= 0),
  ADD CONSTRAINT public_summary_facets_valid CHECK (hm.valid_public_facets(facets)),
  ADD CONSTRAINT public_summary_facets_reported CHECK (total_status = 'REPORTED' OR facets = '{}'),
  ADD CONSTRAINT public_summary_overview_lists_every_study CHECK (cardinality(filter_terms) > 0 OR suppressed_study_count = 0);

ALTER TABLE hm.release_check
  DROP CONSTRAINT release_check_check_name_check,
  ADD CONSTRAINT release_check_check_name_check
    CHECK (check_name IN ('participant_count', 'null_status', 'relationship_unmapped',
                          'demography_conflict', 'baseline_coverage',
                          'unit_inconsistent', 'unit_missing', 'quantity_value_conflict',
                          'enum_value_invalid', 'public_facets', 'overview_row'));
COMMIT;
