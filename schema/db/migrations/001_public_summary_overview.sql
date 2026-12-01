-- Connect to bdc_dp_hm_index as the approved migration identity.
-- No rows are changed, inserted or published. Existing invalid rows abort the transaction.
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

ALTER TABLE hm.public_summary
  DROP CONSTRAINT public_summary_filter_terms_check,
  ADD CONSTRAINT public_summary_filter_terms_check CHECK (cardinality(filter_terms) BETWEEN 0 AND 2),
  ADD CONSTRAINT public_summary_filter_terms_canonical CHECK (hm.valid_public_identifiers(filter_terms, true)),
  ADD CONSTRAINT public_summary_listed_studies_valid CHECK (hm.valid_public_identifiers(listed_studies, false)),
  ADD CONSTRAINT public_summary_total_nonnegative CHECK (total_count >= 0),
  ADD CONSTRAINT public_summary_suppressed_nonnegative CHECK (suppressed_study_count >= 0);
COMMIT;
