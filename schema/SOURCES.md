# Schema provenance

- `./bdchm/ext/summary.yaml`, `generate_summary_profiles.py`, `tests/test_summary_profiles.py`: copied unchanged from
  study-palette branch `193-merge-disclosure-policy` (commit `6af52b3`). `summary-profiles.yaml` is generated
  from them and matches that branch's copy byte for byte.
- `../scripts/legacy-summary.yaml`: the earlier `./bdchm/ext/summary.yaml`, frozen for the existing Elasticsearch and
  Postgres search paths until their responses are validated against a profile.
- `./bdchm/ext/terms.yaml`: existing checked-in term schema.
- `./bdchm/bdchm.yaml`: RTIInternational/NHLBI-BDC-DMC-HM