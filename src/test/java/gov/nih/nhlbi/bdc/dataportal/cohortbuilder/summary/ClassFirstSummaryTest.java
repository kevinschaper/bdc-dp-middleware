package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ClassFirstSummaryTest {
    private static SummaryRows.ConditionSummary condition(int count, int present) {
        var value = new SummaryRows.ConditionSummary("condition-present", "MONDO:0005148",
                "PRESENT", "ONESELF", BigInteger.valueOf(present), null, List.of());
        return new SummaryRows.ConditionSummary("condition", "MONDO:0005148", null, null,
                BigInteger.valueOf(count), null, present == 0 ? List.of() : List.of(value));
    }
    private static SummaryRows.StudySummary study(String id, int total, SummaryRows.ConditionSummary condition) {
        return new SummaryRows.StudySummary(id, BigInteger.valueOf(total), List.of(), List.of(),
                List.of(condition), List.of(), List.of(), List.of());
    }
    @Test void mergesIdsAndRetainsPerStudyCountsWithoutInventingSuppressedCells() {
        var rows = new SummaryRows.SummaryResponse("release", List.of(), List.of("condition"), BigInteger.TWO,
                List.of(new SummaryRows.SummaryTerm("MONDO:0005148", "type 2 diabetes", "MONDO", List.of())),
                List.of(), List.of(), List.of(study("s1", 9, condition(8, 5)), study("s2", 7, condition(6, 0))));
        var result = ClassFirstSummary.from(rows);
        assertThat(result.studies()).extracting(SummaryModels.StudySummary::participant_count)
                .containsExactly(BigInteger.valueOf(9), BigInteger.valueOf(7));
        assertThat(result.summary().conditions()).hasSize(1);
        var condition = result.summary().conditions().getFirst();
        assertThat(condition.studies()).extracting(SummaryModels.StudyContribution::participant_count)
                .containsExactly(BigInteger.valueOf(8), BigInteger.valueOf(6));
        assertThat(condition.values()).hasSize(1);
        assertThat(condition.values().getFirst().studies()).containsExactly(
                new SummaryModels.StudyContribution("s1", BigInteger.valueOf(5)));
        assertThat(result.terms().get("MONDO:0005148").label()).isEqualTo("type 2 diabetes");
        assertThat(result.summary().measurements()).isNull();
        assertThat(result.filter()).containsExactly("condition");
    }
    @Test void rejectsSameIdWithConflictingConcepts() {
        var other = new SummaryRows.ConditionSummary("condition", "HP:0000822", null, null,
                BigInteger.TWO, null, List.of());
        var rows = new SummaryRows.SummaryResponse("release", List.of(), List.of(), BigInteger.ONE,
                List.of(), List.of(), List.of(), List.of(study("s1", 9, condition(8, 5)), study("s2", 7, other)));
        assertThatThrownBy(() -> ClassFirstSummary.from(rows)).hasMessageContaining("Conflicting metadata");
    }
}
