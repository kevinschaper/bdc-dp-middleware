# Class-first summary API

Both Elasticsearch `summary` and PostgreSQL `search` use the class-first response. The v1 flat-file distribution exposes `summary` only. Filters, routing, release validation and backend selection are unchanged.

## UI migration

Root `studies` contains matching study totals and optional names. Facets moved from `studies[].conditions` (and other class arrays) to `summary.conditions`. Each facet
and each recursive value carries its own `studies` contributions. Join these entries by `research_study`; absent contributions are not zeros. Summing study counts gives
reported study participants, not a distinct-person union across studies. Race values can overlap. The client must keep unfiltered overview counts separately if it needs denominators after filtering.

`terms` is now a CURIE-keyed dictionary. GraphQL exposes it as an output-only `TermDictionary` scalar because GraphQL object fields cannot be dynamic CURIE keys.
Request `terms` without a sub-selection; access `terms[curie].label` in the UI. The separate `terms(query, limit, offset)` operation is unchanged.

```graphql
query GetSummary($filter: SummaryFilterInput, $focus: [ID!]) {
  summary(filter: $filter, focus: $focus) {
    release
    min_count
    filter
    focus
    terms
    studies { research_study name participant_count }
    summary {
      participants {
        id summarized_slot
        studies { research_study participant_count }
        values { id bin_low bin_high bin_unit studies { research_study participant_count } }
      }
      demographics {
        id summarized_slot
        studies { research_study participant_count }
        values { id sex race ethnicity studies { research_study participant_count } }
      }
      conditions {
        id condition_concept
        studies { research_study participant_count }
        values {
          id condition_concept condition_status relationship_to_participant
          studies { research_study participant_count }
        }
      }
    }
  }
}
```

For PostgreSQL use `search` in place of the outer `summary` operation (the nested`summary` field remains unchanged). Example variables:

```json
{"filter":{"condition":{"concept":"MONDO:0005148","selection":"INCLUDE"}}}
```

For page load use `{"filter":null}`. EXCLUDE remains explicit ABSENT. AND/OR selection semantics and stable summary IDs are unchanged. Live implementations still support exact condition focus, without KG expansion.

## Availability and limits

- Live backends currently populate participants (index age), demographics and conditions.
- Procedures, drug exposures and measurements are null/unavailable in live responses; empty supported arrays mean no reportable entries. This migration does not implement temporal or numeric filtering or most-recent-measurement selection.
- The optional `suppressed_study_count` is omitted by live implementations because the internal aggregate response does not currently carry that count. It is not inferred from visible contributions. The schema permits this omission.
- Participant-level `records` are not exposed on this public GraphQL API.
- Flat-file v1 uses the upstream class-first overview and fasting-glucose examples unchanged. The local T2D INCLUDE example retains its illustrative 90/80 study counts and synthetic distributions, transposed into class-first form. Unmatched scenarios continue to return null; contradictory condition inputs still return errors.