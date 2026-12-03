# Baseline age: what it is, and where the schema and code disagree

"Baseline age" is a participant's age at the visit their study treats as its starting
point. The database schema says age summaries should use it. The summary code doesn't, and
nothing fills it today: the sample data couldn't produce it, and the alternative the code
uses is empty too.

This page describes the state of the repository as of 2026-12-02. It's a write-up of an
open issue, not a decision.

## What it is

BDC-HM ([`synthetic/bdchm.yaml`](../synthetic/bdchm.yaml)) records ages in days, from two
places:

- **`Participant.age_at_index`:** age at the study's index date (`index_timepoint`), the
  date used to anchor obfuscated dates. It's optional.
- **`Visit.age_at_visit_start`:** age at each visit. A participant usually has several
  visits, and `Visit.name` is an optional free-text label such as "ARIC EXAM 1".

A baseline age picks one of those visits per study, the baseline exam, and uses the
participant's age at that visit. This gives each participant one comparable age.

## How the schema models it

In [`schema/db/hm_index.yaml`](../schema/db/hm_index.yaml) and
[`schema/db/hm_index.sql`](../schema/db/hm_index.sql):

| Piece | Role |
|---|---|
| `hm.study_baseline (release, research_study_id, baseline_visit_name)` | Curators pick, per release and study, the visit name that counts as baseline. Its comment says this name "must be shown wherever that age is displayed". |
| `hm.participant_attribute.baseline_visit_id` | The participant's visit whose `Visit.name` matches their study's `baseline_visit_name`. NULL if they didn't attend it. |
| `hm.participant_attribute.age_at_baseline_days` | That visit's `age_at_visit_start`. Participants without it aren't counted as having an age. |
| `hm.participant_attribute.age_at_index_days` | Copied from `Participant.age_at_index` "for fidelity". The schema says it's NULL for everyone and summaries don't use it. |
| `baseline_coverage` release check | Reports, per study, how many participants have a baseline age. |

The schema also sets the binning rule. Harmonized ages are whole years × 365, so bins
convert with 365: a band [45, 55) is days 16425 to 20075. Its docs warn that using 365.25
would move everyone at exactly a lower bound into the band below: 45 years is stored as
16425, which is below `ceil(45 × 365.25)` = 16437.

## What the code actually does

Every age summary uses `age_at_index`, not baseline age:

- **PostgreSQL search**
  ([`PostgresSearchService.java`](../src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/postgres/PostgresSearchService.java)):
  the comment says "Match the current summary contract's INDEX age semantics, never
  substitute baseline age". The SQL bins `age_at_index_days` with bounds 16437, 20089,
  23742 and 29220, which are `ceil(years × 365.25)`, the factor the schema warns against.
- **Elasticsearch summaries**
  ([`SummaryAgeBins.java`](../src/main/java/gov/nih/nhlbi/bdc/dataportal/cohortbuilder/summary/SummaryAgeBins.java)):
  bins the ES field `age_at_index` with the same 365.25 ceiling.
- **API contract** ([`schema/summary.yaml`](../schema/summary.yaml),
  `src/main/resources/graphql/core/summary.graphqls`): the only age slot is
  `age_at_index`, described as "Participants by age_at_index, binned". There's no baseline
  age, and nowhere to show the baseline visit name.
- **Test data**
  ([`src/test/resources/postgres/fixture.sql`](../src/test/resources/postgres/fixture.sql)):
  it fills both columns. The index ages sit on the 365.25 bounds (16437, 20089) and the
  baseline ages on the 365 ones (16425, 20075). `PostgresSearchIntegrationTest` asserts
  that a participant with only a baseline age is not counted.

So the schema and the code contradict each other on two points: which column to bin, and
which factor to use.

## What the data can support

From the bundled `study_one` and `study_two` data (`src/main/resources/data/`):

- **No `age_at_index`:** none of the 1,000 Participant records has it. That matches the
  schema's note, so the code's age summaries would always be empty.
- **No visit names:** none of the 3,831 Visit records has a `name`. Baseline matching
  depends on `Visit.name`, so `baseline_visit_id` and `age_at_baseline_days` can't be
  filled either.
- **Visit ages are there:** every visit has `age_at_visit_start`, and all are multiples
  of 365. Every participant has at least one visit.
- **Nothing fills `hm.study_baseline`:** no curated data, command or loader exists for it.
  The `baseline_coverage` check is declared but not implemented.

## The issue, in short

1. The schema chose baseline age with ×365 binning. The API and both search backends use
   `age_at_index` with ×365.25. One side needs to change.
2. Neither age can be filled from the current data: `age_at_index` is absent, and baseline
   matching needs visit names the data doesn't have.
3. Baseline age needs curation that doesn't exist yet: a `study_baseline` row per study
   and release, plus a way to show the baseline visit name with the age, which the API
   contract has no field for.
4. A data-driven fallback is possible but not specified anywhere, for example the
   participant's earliest `age_at_visit_start` when there's no named baseline. That would
   change what "age" means, so it's a modelling decision, not just a code change.

[`schema/db/README.md`](../schema/db/README.md) is marked "AI Generated README - has not
been fully curated by a human yet", so treat its baseline description as a proposal, not
an agreed decision.

## Open decisions

- Which age the summaries use: baseline age, `age_at_index`, or a fallback such as the
  earliest visit age.
- Which conversion factor bins use (365 or 365.25), in both search backends and the
  fixtures.
- Where the baseline visit names come from, and who curates `hm.study_baseline`.
- Whether the summary API should carry the baseline visit name alongside the age.
- What a `parse-participant-attribute` command would fill, once the above is decided.
