package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.math.BigDecimal;
import java.util.Map;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.Commands;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Mapping and command-line behavior that need no database; filling hm.event is in
 * ParseMeasurementObservationEventCommandPgTest.
 */
class ParseMeasurementObservationEventCommandTest {

    private static final JsonMapper JSON = EventParseCommand.JSON;
    private static final Map<String, Integer> ORDINALS = Map.of("p1", 7);
    private static final ParseMeasurementObservationEventCommand COMMAND = new ParseMeasurementObservationEventCommand();

    private static Object[] row(String json, ReleaseParseCommand.Problems noted) throws Exception {
        EventParseCommand.Pending pending = COMMAND.parse("2026.10", "m1", "SYNTH1-MeasurementObservation--data.yaml",
                JSON.readTree(json));
        Integer ordinal = pending.participant() == null ? null : ORDINALS.get(pending.participant());
        return COMMAND.complete(pending, ordinal, noted);
    }

    private static Object[] row(String json) throws Exception {
        return row(json, new ReleaseParseCommand.Problems());
    }

    @Test
    void helpAndUsageErrors() {
        assertThat(Commands.dispatch("parse-measurement-observation-event", "--help").orElseThrow())
                .isEqualTo(CliCommand.EXIT_OK);
        assertThat(Commands.dispatch("parse-measurement-observation-event", "2026.10").orElseThrow())
                .isEqualTo(CliCommand.EXIT_ERROR);
    }

    @Test
    void mapsAnObservationToItsEventColumns() throws Exception {
        ReleaseParseCommand.Problems noted = new ReleaseParseCommand.Problems();
        Object[] row = row("""
                {"id": "m1", "associated_participant": "p1", "associated_visit": "v1", "age_at_observation": 24090,
                 "observation_type": "OMOP:3038553", "method_type": "CALIBRATED", "qualifier": "AVERAGE",
                 "associated_assay": {"id": "a1", "method": "MMO:0000133"},
                 "value_quantity": {"id": "q1", "value_decimal": 5.40, "unit": "mg/dL", "operator": "<"}}""", noted);
        assertThat(row).containsExactly("2026.10", "m1", "MeasurementObservation",
                "SYNTH1-MeasurementObservation--data.yaml", null, 7, "v1", 24090, null, "age_at_observation",
                "OMOP:3038553", null, null, new BigDecimal("5.40"), "<", "mg/dL");
        assertThat(noted.isEmpty()).isTrue();
    }

    @Test
    void valueIntegerIsTheFallbackAndValueDecimalWinsAConflict() throws Exception {
        assertThat(row("{\"associated_participant\": \"p1\", \"value_quantity\": {\"value_integer\": 12}}")
                [EventParseCommand.VALUE_NUMERIC]).isEqualTo(new BigDecimal("12"));

        ReleaseParseCommand.Problems noted = new ReleaseParseCommand.Problems();
        Object[] row = row("{\"associated_participant\": \"p1\", \"observation_type\": \"X\", "
                + "\"value_quantity\": {\"value_decimal\": 12.5, \"value_integer\": 12}}", noted);
        assertThat(row[EventParseCommand.VALUE_NUMERIC]).isEqualTo(new BigDecimal("12.5"));
        assertThat(noted.lines()).containsExactly(
                "1 with value_quantity.value_decimal and value_integer different (value_decimal written) (e.g. m1)");

        ReleaseParseCommand.Problems equal = new ReleaseParseCommand.Problems();
        row("{\"associated_participant\": \"p1\", \"observation_type\": \"X\", "
                + "\"value_quantity\": {\"value_decimal\": 12.0, \"value_integer\": 12}}", equal);
        assertThat(equal.isEmpty()).as("equal values aren't a conflict").isTrue();
    }

    @Test
    void decimalsAreCopiedExactly() throws Exception {
        assertThat(row("{\"associated_participant\": \"p1\", "
                + "\"value_quantity\": {\"value_decimal\": 0.123456789012345678901234567890}}")
                [EventParseCommand.VALUE_NUMERIC]).hasToString("0.123456789012345678901234567890");
    }

    @Test
    void nonNumericValuesLeaveValueNumericNull() throws Exception {
        Object[] concept = row("{\"associated_participant\": \"p1\", \"observation_type\": \"X\", "
                + "\"value_quantity\": {\"value_concept\": \"normal weight\"}}");
        assertThat(concept[EventParseCommand.VALUE_NUMERIC]).isNull();
        Object[] string = row("{\"associated_participant\": \"p1\", \"observation_type\": \"X\", "
                + "\"value_string\": \"high\"}");
        assertThat(string[EventParseCommand.VALUE_NUMERIC]).isNull();
        assertThat(string[EventParseCommand.UNIT]).isNull();
    }

    @Test
    void aMissingObservationTypeIsNotAvailable() throws Exception {
        ReleaseParseCommand.Problems noted = new ReleaseParseCommand.Problems();
        assertThat(row("{\"associated_participant\": \"p1\"}", noted)[EventParseCommand.CONCEPT]).isEqualTo("N/A");
        assertThat(noted.lines()).containsExactly("1 with no observation_type (written as N/A) (e.g. m1)");
    }

    @Test
    void badValuesAreRejected() {
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", "
                + "\"value_quantity\": {\"value_decimal\": \"5.4\"}}"))
                .hasMessage("with a bad value_quantity.value_decimal (not a number)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", "
                + "\"value_quantity\": {\"value_integer\": 1.5}}"))
                .hasMessage("with a bad value_quantity.value_integer (not a whole number)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", \"value_quantity\": 5}"))
                .hasMessage("with a bad value_quantity (not an object)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", "
                + "\"value_quantity\": {\"unit\": [\"mg\"]}}"))
                .hasMessage("with a bad value_quantity.unit (not a single value)");
        assertThatThrownBy(() -> row("{\"associated_participant\": \"p1\", \"age_at_observation\": 1.5}"))
                .hasMessage("with a bad age_at_observation (not a whole number)");
    }
}
