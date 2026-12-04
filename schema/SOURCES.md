# Schema provenance

- `./bdchm/ext/summary.yaml`, `./scripts/generate_summary_profiles.py`, `tests/test_summary_profiles.py`: copied from
  study-palette branch `193-merge-disclosure-policy` (commit `6af52b3`), then changed here: the `records` slot and its
  `ParticipantRecords` class were removed, with the profiles' rule forbidding `records` and the tests for it.
  `./app/summary-profiles.yaml` is generated from them.
- `../scripts/legacy-summary.yaml`: the earlier `./bdchm/ext/summary.yaml`, frozen for the existing Elasticsearch and
  Postgres search paths until their responses are validated against a profile.
- `./bdchm/ext/terms.yaml`: existing checked-in term schema.
- `./bdchm/bdchm.yaml`: RTIInternational/NHLBI-BDC-DMC-HM