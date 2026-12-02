-- Connect to bdc_dp_metadata as the approved migration identity.
-- Records what the overview was computed under (policy overview section) on catalog.release, and
-- adds discovery_count_eligible to the eligibility decision and catalog.consent_group_current. The
-- overview's total, studies and facets are its row in hm.public_summary (migration 001). Columns
-- are nullable so existing releases stay valid; release_overview_complete makes them mandatory once
-- a release is active. An existing active release without them aborts the transaction: compute its
-- overview, or set it back to loading, before applying. Existing eligibility decisions get
-- discovery_count_eligible false until they are decided again.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5min';

ALTER TABLE catalog.release
  ADD COLUMN overview_policy_version   integer,       -- disclosure policy the overview was shaped under
  ADD COLUMN eligibility_fingerprint   text,          -- consent eligibility the overview was computed against
  ADD COLUMN overview_computed_at      timestamptz,
  ADD CONSTRAINT release_overview_complete
    CHECK (status <> 'active' OR num_nulls(overview_policy_version, eligibility_fingerprint,
                                           overview_computed_at) = 0);

ALTER TABLE catalog.consent_group_eligibility
  ADD COLUMN discovery_count_eligible boolean NOT NULL DEFAULT false;
ALTER TABLE catalog.consent_group_eligibility
  ALTER COLUMN discovery_count_eligible DROP DEFAULT;

-- The view gains a column in the middle, so it is recreated, and its grants with it.
DROP VIEW catalog.consent_group_current;
CREATE VIEW catalog.consent_group_current AS
  WITH meaning AS (
    SELECT DISTINCT ON (consent_group_id) *
    FROM catalog.consent_group
    ORDER BY consent_group_id, version DESC
  ), decision AS (
    SELECT DISTINCT ON (consent_group_id) *
    FROM catalog.consent_group_eligibility
    ORDER BY consent_group_id, version DESC
  )
  SELECT m.consent_group_id, m.version, m.study_accession, m.dbgap_abbreviation, m.primary_data_use,
         m.modifiers, m.disease_restriction, m.source_consent_text, m.curated_by, m.reviewed_by,
         m.curated_on,
         d.version                                                        AS eligibility_version,
         coalesce(d.consent_group_version = m.version, false)             AS eligibility_is_current,
         coalesce(d.consent_group_version = m.version AND d.discovery_count_eligible, false) AS discovery_count_eligible,
         coalesce(d.consent_group_version = m.version AND d.exact_count_eligible, false) AS exact_count_eligible,
         coalesce(d.consent_group_version = m.version AND d.sharing_eligible, false)     AS sharing_eligible,
         d.eligibility_approved_by,
         d.approved_on
  FROM meaning m
  LEFT JOIN decision d USING (consent_group_id);
GRANT SELECT, INSERT, UPDATE, DELETE ON catalog.consent_group_current TO rebuild_job;
GRANT SELECT ON catalog.consent_group_current TO api_search, api_counting;
COMMIT;
