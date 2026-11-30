package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.Commands;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Mapping and command-line behavior that need no database; filling hm.event is in ParseConditionEventCommandPgTest. */
class ParseConditionEventCommandTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<String, Integer> ORDINALS = Map.of("p1", 7);

    private static int parse(String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "parse-condition-event";
        System.arraycopy(args, 0, all, 1, args.length);
        return Commands.dispatch(all).orElseThrow();
    }

    private static String errors(String... args) {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertThat(parse(args)).isEqualTo(CliCommand.EXIT_ERROR);
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private static Object[] row(String json, ReleaseParseCommand.Problems notAvailable) throws Exception {
        JsonNode node = JSON.readTree(json);
        ParseConditionEventCommand command = new ParseConditionEventCommand();
        EventParseCommand.Pending pending = command.parse("2026.10", "c1", "SYNTH1-Condition--data.yaml", node);
        Integer ordinal = pending.participant() == null ? null : ORDINALS.get(pending.participant());
        return command.complete(pending, ordinal, notAvailable);
    }

    @Test
    void takesTheSameOptionsAsTheOtherParseCommands() {
        assertThat(errors("--source.db.name=src")).contains("parse-condition-event: missing RELEASE");
        assertThat(errors("2026.10")).contains("missing --source.db.name");
        assertThat(errors("--source.db.name=src", "bad release")).contains("invalid release name");
        assertThat(parse("--help")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(parse("--db.host=127.0.0.1", "--db.port=1", "--source.db.name=src", "2026.10"))
                .isEqualTo(CliCommand.EXIT_ERROR);
    }

    @Test
    void mapsAConditionToItsEventColumns() throws Exception {
        ReleaseParseCommand.Problems notAvailable = new ReleaseParseCommand.Problems();
        Object[] row = row("""
                {"id": "c1", "associated_participant": "p1", "associated_visit": "v1",
                 "age_at_condition_start": 22043, "age_at_condition_end": 22410.0,
                 "condition_concept": "MONDO:0005148", "condition_provenance": "PATIENT_SELF-REPORTED_CONDITION",
                 "condition_status": "PRESENT", "relationship_to_participant": "ONESELF",
                 "associated_evidence": "self-report questionnaire"}""", notAvailable);
        assertThat(row).containsExactly("2026.10", "c1", "Condition", "SYNTH1-Condition--data.yaml",
                "PATIENT_SELF-REPORTED_CONDITION", 7, "v1", 22043, 22410, "age_at_condition_start",
                "MONDO:0005148", "PRESENT", "ONESELF", null, null, null);
        assertThat(notAvailable.isEmpty()).isTrue();
    }

    @Test
    void missingRequiredValuesAreNotAvailableAndOptionalOnesNull() throws Exception {
        ReleaseParseCommand.Problems notAvailable = new ReleaseParseCommand.Problems();
        Object[] row = row("""
                {"associated_participant": "p1", "associated_visit": null, "age_at_condition_start": null,
                 "condition_concept": " ", "condition_status": null}""", notAvailable);
        assertThat(row).containsExactly("2026.10", "c1", "Condition", "SYNTH1-Condition--data.yaml",
                null, 7, null, null, null, "age_at_condition_start", "N/A", null, "N/A", null, null, null);
        assertThat(notAvailable.lines()).containsExactly(
                "1 with no condition_concept (written as N/A) (e.g. c1)",
                "1 with no relationship_to_participant (written as N/A) (e.g. c1)");
    }

    @Test
    void aConditionWithoutAnOrdinalIsSkippedAndNotCountedAsNotAvailable() throws Exception {
        ReleaseParseCommand.Problems notAvailable = new ReleaseParseCommand.Problems();
        assertThat(row("{\"associated_participant\": \"p2\"}", notAvailable)).isNull();
        assertThat(row("{}", notAvailable)).isNull();
        assertThat(notAvailable.isEmpty()).isTrue();
    }

    @Test
    void badValuesAreRejected() {
        ReleaseParseCommand.Problems notAvailable = new ReleaseParseCommand.Problems();
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", \"age_at_condition_start\": 1.5}",
                notAvailable)).hasMessage("with a bad age_at_condition_start (not a whole number)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", \"age_at_condition_end\": \"12\"}",
                notAvailable)).hasMessage("with a bad age_at_condition_end (not a number)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", \"age_at_condition_end\": 3e10}",
                notAvailable)).hasMessage("with a bad age_at_condition_end (out of range)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", \"condition_concept\": [\"a\"]}",
                notAvailable)).hasMessage("with a bad condition_concept (not a single value)");
    }

    @Test
    void fileNameDropsTheDirectories() {
        assertThat(EventParseCommand.fileName("/a/b/SYNTH1-Condition--data.yaml"))
                .isEqualTo("SYNTH1-Condition--data.yaml");
        assertThat(EventParseCommand.fileName("C:\\data\\x.yaml")).isEqualTo("x.yaml");
        assertThat(EventParseCommand.fileName("x.yaml")).isEqualTo("x.yaml");
    }
}
