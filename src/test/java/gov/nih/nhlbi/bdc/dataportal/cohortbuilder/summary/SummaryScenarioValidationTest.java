package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.shared.ApiException;
import static org.assertj.core.api.Assertions.*;

class SummaryScenarioValidationTest {
    @TempDir Path directory;
    private static final String VALID = "release: test\nmin_count: 10\n";

    private SummaryService load(String manifest, String yaml) throws Exception {
        Files.writeString(directory.resolve("scenarios.json"), manifest);
        Files.writeString(directory.resolve("SYNTHETIC.test.yaml"), yaml);
        return new SummaryService(new FileSystemResource(directory.resolve("scenarios.json")));
    }

    @Test void rejectsEmptyManifestAndUnsafeFilenames() {
        assertThatThrownBy(() -> load("[]", VALID)).hasMessageContaining("No summary scenarios");
        for (String entry : List.of("{}", "{\"file\":\"../secret.yaml\"}", "{\"file\":\"ordinary.yaml\"}")) {
            assertThatThrownBy(() -> load("[" + entry + "]", VALID))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("filename");
        }
    }

    @Test void rejectsInvalidDocumentsAndMetadata() {
        String manifest = "[{\"file\":\"SYNTHETIC.test.yaml\"}]";
        assertThatThrownBy(() -> load(manifest, "- not-an-object\n"))
                .hasMessageContaining("must be an object");
        for (String yaml : List.of("min_count: 10\n", "release: test\n",
                "release: test\nmin_count: 0\n", "release: test\nmin_count: -1\n")) {
            assertThatThrownBy(() -> load(manifest, yaml)).hasMessageContaining("Invalid summary metadata");
        }
        assertThatThrownBy(() -> load(manifest, VALID + "unexpected: true\n"))
                .isInstanceOf(com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException.class);
    }

    @Test void rejectsMismatchedFocusAndResponseFilter() {
        assertThatThrownBy(() -> load("[{\"file\":\"SYNTHETIC.test.yaml\",\"focus\":[\"MONDO:1\"]}]", VALID))
                .hasMessageContaining("Scenario focus differs");
        assertThatThrownBy(() -> load("[{\"file\":\"SYNTHETIC.test.yaml\",\"responseFilter\":[\"id\"]}]", VALID))
                .hasMessageContaining("Scenario filter differs");
        assertThatThrownBy(() -> load("[{\"file\":\"SYNTHETIC.test.yaml\",\"filter\":{\"condition\":{}}}]", VALID))
                .hasMessageContaining("require responseFilter");
    }

    @Test void ignoresRecordPayloadButPreservesAggregateMetadata() throws Exception {
        var service = load("[{\"file\":\"SYNTHETIC.test.yaml\"}]", VALID + "records:\n  - participant: secret\n");
        assertThat(service.summary(null, null).release()).isEqualTo("test");
        assertThat(service.summary(null, null).min_count()).isEqualTo(10);
    }

    @Test void malformedOrExtendedConditionsNeverMatchReviewedScenario() throws Exception {
        var service = new SummaryService(new ClassPathResource("summary/scenarios.json"));
        for (Object condition : List.of("not-an-object",
                Map.of("concept", "MONDO:0005148", "selection", "INCLUDE", "extra", true),
                Map.of("concept", 123, "selection", "INCLUDE"),
                Map.of("concept", "MONDO:0005148", "selection", "INCLUDE", "relationship", 123),
                Map.of("concept", "MONDO:0005148"),
                Map.of("concept", "MONDO:0005148", "selection", "INVALID"))) {
            assertThat(service.summary(Map.of("condition", condition), null)).isNull();
        }
        assertThat(service.summary(Map.of("condition", Map.of("concept", "MONDO:0005148", "selection", "INCLUDE"),
                "summaryId", "extra"), null)).isNull();
    }

    @Test void consistentSelectionAndStatusMatchButConflictsFail() throws Exception {
        var service = new SummaryService(new ClassPathResource("summary/scenarios.json"));
        var expected = service.summary(Map.of("condition", Map.of("concept", "MONDO:0005148", "selection", "INCLUDE")), null);
        assertThat(expected).isNotNull();
        assertThat(service.summary(Map.of("condition", Map.of("concept", "MONDO:0005148", "selection", "INCLUDE", "status", "PRESENT")), null))
                .isEqualTo(expected);
        assertThatThrownBy(() -> service.summary(Map.of("condition", Map.of("concept", "MONDO:0005148", "selection", "EXCLUDE", "status", "PRESENT")), null))
                .isInstanceOf(ApiException.class).hasMessageContaining("disagree");
    }
}
