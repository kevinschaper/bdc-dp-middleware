package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import tools.jackson.databind.JsonNode;

/**
 * The {@code parse-condition-event} command: fills one release's Condition rows of
 * hm.event from the Condition objects that the {@code load} command stored in a
 * json_object table. See {@link #USAGE}, {@link EventParseCommand} for how every event
 * command reads, skips and writes, and {@link ReleaseParseCommand} for the options,
 * transaction and exit status of every parse-x command.
 *
 * <p>The columns, per ConditionEvent in schema/db/hm_index.yaml, copied without recoding:
 * record_provenance is {@code condition_provenance}, visit_id is {@code associated_visit},
 * age_start_days and age_end_days are {@code age_at_condition_start} and
 * {@code age_at_condition_end}, age_start_slot is {@value #AGE_SLOT}, concept is
 * {@code condition_concept} and status is {@code condition_status}, relationship is
 * {@code relationship_to_participant}. Concept and relationship are required. value_numeric,
 * value_operator and unit don't apply to conditions and stay NULL.
 */
public class ParseConditionEventCommand extends EventParseCommand {

    public static final String CONDITION_TYPE = "Condition";
    public static final String AGE_SLOT = "age_at_condition_start";

    public static final String USAGE = eventUsage("parse-condition-event", CONDITION_TYPE,
            """
              A missing condition_concept or relationship_to_participant is written as N/A.
            """);

    private static final SortedMap<Integer, String> REQUIRED = Collections.unmodifiableSortedMap(new TreeMap<>(
            Map.of(CONCEPT, "condition_concept", RELATIONSHIP, "relationship_to_participant")));

    @Override
    protected String name() {
        return "parse-condition-event";
    }

    @Override
    protected String usage() {
        return USAGE;
    }

    @Override
    protected String sourceType() {
        return CONDITION_TYPE;
    }

    @Override
    protected String sourceClass() {
        return CONDITION_TYPE;
    }

    @Override
    protected SortedMap<Integer, String> required() {
        return REQUIRED;
    }

    @Override
    protected Pending parse(String release, String id, String file, JsonNode condition) throws BadValue {
        Object[] row = newRow(release, id, file);
        row[RECORD_PROVENANCE] = text(condition, "condition_provenance");
        row[VISIT_ID] = text(condition, "associated_visit");
        row[AGE_START_DAYS] = days(condition, "age_at_condition_start");
        row[AGE_END_DAYS] = days(condition, "age_at_condition_end");
        row[AGE_START_SLOT] = AGE_SLOT;
        row[CONCEPT] = text(condition, "condition_concept");
        row[STATUS] = text(condition, "condition_status");
        row[RELATIONSHIP] = text(condition, "relationship_to_participant");
        return new Pending(id, text(condition, "associated_participant"), row);
    }
}
