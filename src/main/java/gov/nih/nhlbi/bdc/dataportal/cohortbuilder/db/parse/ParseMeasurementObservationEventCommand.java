package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import tools.jackson.databind.JsonNode;

/**
 * The {@code parse-measurement-observation-event} command: fills one release's
 * MeasurementObservation rows of hm.event from the MeasurementObservation objects that
 * the {@code load} command stored in a json_object table. See {@link #USAGE},
 * {@link EventParseCommand} for how every event command reads, skips and writes, and
 * {@link ReleaseParseCommand} for the options, transaction and exit status of every
 * parse-x command.
 *
 * <p>The columns, per MeasurementObservationEvent in schema/db/hm_index.yaml, copied
 * without recoding: visit_id is {@code associated_visit}, age_start_days is
 * {@code age_at_observation}, age_start_slot is {@value #AGE_SLOT}, concept is
 * {@code observation_type} (required), value_numeric is {@code value_quantity.value_decimal},
 * else {@code value_quantity.value_integer}, value_operator is {@code value_quantity.operator}
 * (e.g. "&lt;", as given) and unit is {@code value_quantity.unit}. record_provenance,
 * age_end_days, status and relationship have no MeasurementObservation slot and stay NULL.
 *
 * <p>An observation whose value isn't a number (value_concept, value_string,
 * value_boolean, value_enum) is written with value_numeric NULL. One whose value_decimal
 * and value_integer are both set and differ gets value_decimal, and is counted in the log;
 * the quantity_value_conflict release check reports it too.
 */
public class ParseMeasurementObservationEventCommand extends EventParseCommand {

    public static final String MEASUREMENT_OBSERVATION_TYPE = "MeasurementObservation";
    public static final String AGE_SLOT = "age_at_observation";

    static final String VALUES_DIFFER =
            "with value_quantity.value_decimal and value_integer different (value_decimal written)";

    public static final String USAGE = eventUsage("parse-measurement-observation-event",
            MEASUREMENT_OBSERVATION_TYPE, """
              value_numeric is value_quantity.value_decimal, else value_integer; a missing
              observation_type is written as N/A.
            """);

    private static final SortedMap<Integer, String> REQUIRED = Collections.unmodifiableSortedMap(
            new TreeMap<>(Map.of(CONCEPT, "observation_type")));

    @Override
    protected String name() {
        return "parse-measurement-observation-event";
    }

    @Override
    protected String usage() {
        return USAGE;
    }

    @Override
    protected String sourceType() {
        return MEASUREMENT_OBSERVATION_TYPE;
    }

    @Override
    protected String sourceClass() {
        return MEASUREMENT_OBSERVATION_TYPE;
    }

    @Override
    protected SortedMap<Integer, String> required() {
        return REQUIRED;
    }

    @Override
    protected Pending parse(String release, String id, String file, JsonNode observation) throws BadValue {
        Object[] row = newRow(release, id, file);
        row[VISIT_ID] = text(observation, "associated_visit");
        row[AGE_START_DAYS] = days(observation, "age_at_observation");
        row[AGE_START_SLOT] = AGE_SLOT;
        row[CONCEPT] = text(observation, "observation_type");

        JsonNode quantity = object(observation, "value_quantity");
        BigDecimal decimal = number(quantity, "value_decimal", "value_quantity.value_decimal");
        BigDecimal integer = number(quantity, "value_integer",
                "value_quantity.value_integer");
        if (integer != null && integer.stripTrailingZeros().scale() > 0) {
            throw new BadValue("value_quantity.value_integer", "not a whole number");
        }
        row[VALUE_NUMERIC] = decimal != null ? decimal : integer;
        row[VALUE_OPERATOR] = text(quantity, "operator", "value_quantity.operator");
        row[UNIT] = text(quantity, "unit", "value_quantity.unit");

        List<String> notes = decimal != null && integer != null && decimal.compareTo(integer) != 0
                ? List.of(VALUES_DIFFER) : List.of();
        return new Pending(id, text(observation, "associated_participant"), row, notes);
    }
}
