package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ClassFirstSummaryBoundaryTest {
    private SummaryRows.ConditionSummary condition(BigInteger records) {
        return new SummaryRows.ConditionSummary("condition", "MONDO:0005148", "PRESENT", "ONESELF",
                BigInteger.TWO, records, List.of());
    }

    private SummaryRows.StudySummary study(String id, SummaryRows.ConditionSummary... conditions) {
        return new SummaryRows.StudySummary(id, BigInteger.TEN, List.of(), List.of(),
                List.of(conditions), List.of(), List.of(), List.of());
    }

    private SummaryRows.SummaryResponse response(SummaryRows.StudySummary... studies) {
        return new SummaryRows.SummaryResponse("release", List.of(), List.of(), BigInteger.ONE,
                List.of(), List.of(), List.of(), List.of(studies));
    }

    @Test void rejectsDuplicateStudyContributionsRatherThanDoubleCounting() {
        var value = condition(BigInteger.TWO);
        assertThatThrownBy(() -> ClassFirstSummary.from(response(study("s1", value, value))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate study contribution");
        assertThatThrownBy(() -> ClassFirstSummary.from(response(study("s1", value), study("s1", value))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate study contribution");
    }

    @Test void sortsContributionsAndSumsRecordCountsWithoutCombiningParticipantCounts() {
        var large = new BigInteger("9007199254740993123456789");
        var result = ClassFirstSummary.from(response(study("z", condition(large)), study("a", condition(BigInteger.TWO))));
        var merged = result.summary().conditions().getFirst();
        assertThat(merged.record_count()).isEqualTo(large.add(BigInteger.TWO));
        assertThat(merged.studies()).containsExactly(
                new SummaryModels.StudyContribution("a", BigInteger.TWO),
                new SummaryModels.StudyContribution("z", BigInteger.TWO));
    }

    @Test void missingRecordCountRemainsUnknownRegardlessOfStudyOrder() {
        for (var studies : List.of(
                List.of(study("a", condition(null)), study("b", condition(BigInteger.TWO))),
                List.of(study("b", condition(BigInteger.TWO)), study("a", condition(null))))) {
            var result = ClassFirstSummary.from(response(studies.toArray(SummaryRows.StudySummary[]::new)));
            assertThat(result.summary().conditions().getFirst().record_count()).isNull();
            assertThat(result.summary().conditions().getFirst().studies()).hasSize(2);
        }
    }

    @Test void emptySupportedFacetsRemainDistinctFromUnavailableClasses() {
        var result = ClassFirstSummary.from(response());
        assertThat(result.summary().participants()).isEmpty();
        assertThat(result.summary().demographics()).isEmpty();
        assertThat(result.summary().conditions()).isEmpty();
        assertThat(result.summary().procedures()).isNull();
        assertThat(result.summary().drug_exposures()).isNull();
        assertThat(result.summary().measurements()).isNull();
    }

    @Test void retainsStudyMetadataAndRelationsDuringConversion() {
        var rows = new SummaryRows.SummaryResponse("release", List.of("focus"), List.of("filter"), BigInteger.TEN,
                List.of(), List.of(new SummaryRows.TermRelation("MONDO:1", "is_a", "MONDO:0", "catalog")),
                List.of(new SummaryRows.ResearchStudy("s1", "Study One", "cohort", "program", List.of("PI"))), List.of());
        var result = ClassFirstSummary.from(rows);
        assertThat(result.relations()).containsExactly(new SummaryModels.TermRelation("MONDO:1", "is_a", "MONDO:0", "catalog"));
        assertThat(result.research_studies()).containsExactly(new SummaryModels.ResearchStudy("s1", "Study One", "cohort", "program", List.of("PI")));
        assertThat(result.focus()).containsExactly("focus");
        assertThat(result.filter()).containsExactly("filter");
        assertThat(result.min_count()).isEqualTo(BigInteger.TEN);
    }
}
