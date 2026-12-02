package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.dataformat.yaml.YAMLMapper;

class DisclosurePolicyTest {

    private static DisclosurePolicy read(String yaml) {
        return DisclosurePolicy.read(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void packagedPolicyIsTheCheckedInPolicy() throws Exception {
        var checkedIn = YAMLMapper.builder().build().readTree(Files.readString(Path.of("policy", "disclosure-policy.yaml")));
        var loaded = DisclosurePolicy.load();
        assertThat(loaded.minCount()).isEqualTo(checkedIn.path("counting").path("min_count").intValue());
        assertThat(loaded.policyVersion()).isEqualTo(checkedIn.path("policy_version").intValue());
        assertThat(loaded.minCount()).isGreaterThanOrEqualTo(DisclosurePolicy.MIN_COUNT_FLOOR);
    }

    @Test
    void readsMinCountAndVersion() {
        assertThat(read("policy_version: 3\ncounting:\n  min_count: 12\n")).isEqualTo(new DisclosurePolicy(3, 12));
    }

    @Test
    void rejectsAPolicyBelowTheSchemaFloor() {
        assertThatThrownBy(() -> read("policy_version: 3\ncounting:\n  min_count: 9\n")).hasMessageContaining("floor");
    }

    @Test
    void rejectsAMissingOrMalformedThreshold() {
        assertThatThrownBy(() -> read("policy_version: 3\ncounting: {}\n")).hasMessageContaining("counting.min_count");
        assertThatThrownBy(() -> read("policy_version: 3\ncounting:\n  min_count: ten\n")).hasMessageContaining("integer");
        assertThatThrownBy(() -> read("counting:\n  min_count: 10\n")).hasMessageContaining("policy_version");
    }
}
