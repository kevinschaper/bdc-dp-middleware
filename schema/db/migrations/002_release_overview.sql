-- Connect to bdc_dp_metadata as the approved migration identity.
-- Adds what the overview was computed under and the contributing-study flag (policy overview
-- section); the overview's total and facets are its row in hm.public_summary (migration 001).
-- Columns are nullable so existing rows stay valid; release_overview_complete makes them
-- mandatory once a release is active. An existing active release without overview values aborts
-- the transaction: compute its overview, or set it back to loading, before applying.
BEGIN;
SET LOCAL ROLE bdc_dp_owner;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '5min';

ALTER TABLE catalog.release
  ADD COLUMN contributing_study_count  integer CHECK (contributing_study_count >= 0),
  ADD COLUMN overview_policy_version   integer,       -- disclosure policy the overview was shaped under
  ADD COLUMN eligibility_fingerprint   text,          -- consent eligibility the overview was computed against
  ADD COLUMN overview_computed_at      timestamptz,
  ADD CONSTRAINT release_overview_complete
    CHECK (status <> 'active' OR num_nulls(contributing_study_count, overview_policy_version,
                                           eligibility_fingerprint, overview_computed_at) = 0);

ALTER TABLE catalog.study
  ADD COLUMN contributing boolean NOT NULL DEFAULT false;   -- contributes to the release's overview

-- Grants are unchanged: api_public, api_search and api_counting already read catalog.release,
-- and api_public and api_search read catalog.study.
COMMIT;
