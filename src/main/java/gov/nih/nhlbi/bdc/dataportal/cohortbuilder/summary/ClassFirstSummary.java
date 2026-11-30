package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.math.BigInteger;
import java.util.*;
import java.util.function.*;
import static gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary.SummaryModels.*;

/** Groups existing reportable contributions by stable ID; never computes a person union. */
public final class ClassFirstSummary {
    private ClassFirstSummary() {}
    private record Row<T>(String study, T value) {}
    private record Parts<T>(List<StudyContribution> studies, BigInteger records, List<T> values) {}

    public static SummaryResponse from(SummaryRows.SummaryResponse input) {
        var terms = new TreeMap<String, SummaryTerm>();
        input.terms().forEach(t -> terms.put(t.curie(),
                new SummaryTerm(null, t.label(), t.vocabulary(), t.parents())));
        var studies = input.studies().stream().map(s ->
                new StudySummary(s.research_study(), s.participant_count(), null)).toList();
        var relations = input.relations().stream().map(r ->
                new TermRelation(r.subject(), r.predicate(), r.object(), r.relation_source())).toList();
        var researchStudies = input.research_studies().stream().map(r ->
                new ResearchStudy(r.id(), r.name(), r.research_project_type(), r.program(), r.principal_investigator())).toList();
        // These backends currently implement age, demographic and condition summaries only.
        // Null distinguishes unavailable classes from an empty reportable result.
        var facets = new SummaryFacets(participants(input.studies()), demographics(input.studies()),
                conditions(input.studies()), null, null, null);
        return new SummaryResponse(input.release(), input.focus(), input.filter(), input.min_count(),
                terms, relations, researchStudies, studies, facets, null, null);
    }

    private static <T> List<Row<T>> rows(List<SummaryRows.StudySummary> studies,
                                         Function<SummaryRows.StudySummary, List<T>> field) {
        List<Row<T>> result = new ArrayList<>();
        for (var study : studies)
            for (T value : field.apply(study)) result.add(new Row<>(study.research_study(), value));
        return result;
    }

    private static <T, R> List<R> merge(List<Row<T>> rows, Function<T, String> id,
                                       Function<T, BigInteger> count, Function<T, BigInteger> records,
                                       Function<T, List<T>> children, BiFunction<T, Parts<R>, R> build) {
        Map<String, List<Row<T>>> groups = new TreeMap<>();
        rows.forEach(row -> groups.computeIfAbsent(id.apply(row.value()), ignored -> new ArrayList<>()).add(row));
        List<R> result = new ArrayList<>();
        for (var group : groups.values()) result.add(mergeGroup(group, id, count, records, children, build));
        return List.copyOf(result);
    }

    private static <T, R> R mergeGroup(List<Row<T>> group, Function<T, String> id,
                                       Function<T, BigInteger> count, Function<T, BigInteger> records,
                                       Function<T, List<T>> children, BiFunction<T, Parts<R>, R> build) {
        List<StudyContribution> contributions = new ArrayList<>();
        List<Row<T>> descendants = new ArrayList<>();
        Set<String> seenStudies = new HashSet<>();
        T first = group.getFirst().value();
        R metadata = build.apply(first, new Parts<>(List.of(), null, List.of()));
        for (var row : group) {
            if (!seenStudies.add(row.study())) throw new IllegalArgumentException("Duplicate study contribution for summary ID");
            if (!metadata.equals(build.apply(row.value(), new Parts<>(List.of(), null, List.of()))))
                throw new IllegalArgumentException("Conflicting metadata for summary ID");
            contributions.add(new StudyContribution(row.study(), count.apply(row.value())));
            for (T child : children.apply(row.value())) descendants.add(new Row<>(row.study(), child));
        }
        contributions.sort(Comparator.comparing(StudyContribution::research_study));
        BigInteger recordCount = group.stream().anyMatch(row -> records.apply(row.value()) == null) ? null
                : group.stream().map(row -> records.apply(row.value())).reduce(BigInteger.ZERO, BigInteger::add);
        return build.apply(first, new Parts<>(List.copyOf(contributions), recordCount,
                merge(descendants, id, count, records, children, build)));
    }
    private static List<ParticipantSummary> participants(List<SummaryRows.StudySummary> studies) {
        return merge(rows(studies, SummaryRows.StudySummary::participants), SummaryRows.ParticipantSummary::id,
                SummaryRows.ParticipantSummary::participant_count, SummaryRows.ParticipantSummary::record_count,
                SummaryRows.ParticipantSummary::values, (v, p) -> new ParticipantSummary(v.id(), v.summarized_slot(), p.studies(), p.records(), v.bin_low(), v.bin_high(), v.bin_unit(), p.values()));
    }
    private static List<DemographySummary> demographics(List<SummaryRows.StudySummary> studies) {
        return merge(rows(studies, SummaryRows.StudySummary::demographics), SummaryRows.DemographySummary::id,
                SummaryRows.DemographySummary::participant_count, SummaryRows.DemographySummary::record_count,
                SummaryRows.DemographySummary::values, (v, p) -> new DemographySummary(v.id(), v.summarized_slot(), p.studies(), p.records(), v.sex(), v.race(), v.ethnicity(), p.values()));
    }
    private static List<ConditionSummary> conditions(List<SummaryRows.StudySummary> studies) {
        return merge(rows(studies, SummaryRows.StudySummary::conditions), SummaryRows.ConditionSummary::id,
                SummaryRows.ConditionSummary::participant_count, SummaryRows.ConditionSummary::record_count,
                SummaryRows.ConditionSummary::values, (v, p) -> new ConditionSummary(v.id(), v.condition_concept(), v.condition_status(), v.relationship_to_participant(), p.studies(), p.records(), p.values()));
    }
}
