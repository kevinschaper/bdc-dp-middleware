package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.shared.ApiException;
import static gov.nih.nhlbi.bdc.dataportal.cohortbuilder.shared.ApiException.Code.BAD_USER_INPUT;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary.SummaryModels.SummaryResponse;

/** Loads reviewed examples once. Never calculates or approximates filtered counts. */
@Service
public class SummaryService {
    private record Entry(Map<String,Object> filter,List<String> focus,String file,List<String> responseFilter) {}
    private record Scenario(Map<String,Object> filter,List<String> focus,SummaryResponse response) {}
    private final List<Scenario> scenarios;

    private static final String CONDITION = "condition";
    private static final String CONCEPT = "concept";
    private static final String SELECTION = "selection";
    private static final String STATUS = "status";
    private static final String RELATIONSHIP = "relationship";

    private static final Set<String> CONDITION_FIELDS =
            Set.of(CONCEPT, SELECTION, STATUS, RELATIONSHIP);

    public SummaryService(@Value("${summary.scenarios}") Resource manifest) throws java.io.IOException {
        var json=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
        var yaml=YAMLMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        List<Scenario> loaded=new ArrayList<>();
        try(var input=manifest.getInputStream()) {
            for(var entry:json.readValue(input,Entry[].class)) {
                if(entry.file()==null || !entry.file().matches("SYNTHETIC[.][A-Za-z0-9.-]+[.]yaml"))
                    throw new IllegalArgumentException("Invalid synthetic summary filename.");
                try(var file=manifest.createRelative(entry.file()).getInputStream()) {
                    var document = yaml.readTree(file);
                    if (!(document instanceof com.fasterxml.jackson.databind.node.ObjectNode aggregate))
                        throw new IllegalArgumentException("Summary document must be an object.");
                    aggregate.remove("records");
                    var response = yaml.treeToValue(aggregate, SummaryResponse.class);
                    if(response.release()==null || response.min_count()==null || response.min_count().signum()<1)
                        throw new IllegalArgumentException("Invalid summary metadata.");
                    var focus=entry.focus()==null?List.<String>of():List.copyOf(entry.focus());
                    if(!response.focus().equals(focus)) throw new IllegalArgumentException("Scenario focus differs from response.");
                    List<String> expected=entry.responseFilter();
                    if(expected==null) {
                        if(entry.filter()==null) expected=List.of();
                        else if(entry.filter().get("summaryId") instanceof String id) expected=List.of(id);
                        else throw new IllegalArgumentException("Condition scenarios require responseFilter.");
                    }
                    if(!response.filter().equals(expected)) throw new IllegalArgumentException("Scenario filter differs from response.");
                    var normalizedFilter = entry.filter() == null
                            ? null
                            : normalize(entry.filter());

                    loaded.add(new Scenario(normalizedFilter, focus, response));
                }
            }
        }
        if(loaded.isEmpty()) throw new IllegalArgumentException("No summary scenarios configured.");
        scenarios=List.copyOf(loaded);
    }
    public SummaryResponse summary(Map<String,Object> filter,List<String> focus) {
        var normalized = filter == null ? null : normalize(filter);
        var requested=focus==null?List.<String>of():focus;
        return scenarios.stream().filter(s->Objects.equals(s.filter(),normalized)&&s.focus().equals(requested))
                .findFirst().map(Scenario::response).orElse(null);
    }
    /**
     * Normalize documented condition defaults without broadening scenario matches.
     * Callers handle null filters separately to preserve page-load semantics.
     */
    private static Map<String, Object> normalize(Map<String, Object> filter) {
        if (!filter.keySet().equals(Set.of(CONDITION))) {
            return filter;
        }

        if (!(filter.get(CONDITION) instanceof Map<?, ?> condition)) {
            return filter;
        }

        if (!CONDITION_FIELDS.containsAll(condition.keySet())) {
            return filter;
        }

        Object concept = condition.get(CONCEPT);
        Object relationship = condition.containsKey(RELATIONSHIP)
                ? condition.get(RELATIONSHIP)
                : "ONESELF";

        if (!(concept instanceof String) || !(relationship instanceof String)) {
            return filter;
        }

        Object status = resolveStatus(condition);
        if (status == null) {
            return filter;
        }

        return Map.of(
                CONDITION,
                Map.of(
                        CONCEPT, concept,
                        STATUS, status,
                        RELATIONSHIP, relationship
                )
        );
    }

    private static Object resolveStatus(Map<?, ?> condition) {
        Object selection = condition.get(SELECTION);
        Object status = condition.get(STATUS);

        if (selection == null) {
            return status;
        }

        String selectedStatus;
        if ("INCLUDE".equals(selection)) {
            selectedStatus = "PRESENT";
        } else if ("EXCLUDE".equals(selection)) {
            selectedStatus = "ABSENT";
        } else {
            return null;
        }

        if (status != null && !selectedStatus.equals(status)) {
            throw new ApiException(
                    BAD_USER_INPUT,
                    "selection and status disagree."
            );
        }

        return selectedStatus;
    }

}
