package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.context.WebServerApplicationContext;
import com.fasterxml.jackson.databind.json.JsonMapper;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.BdcDpCohortBuilderApplication;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.shared.ApiException;
import static org.assertj.core.api.Assertions.*;

class FlatSummaryTest {
    @Test void loadsMatchingScenariosAndProducesContractEvidence() throws Exception {
        var service=new SummaryService(new ClassPathResource("summary/scenarios.json"));
        var page=service.summary(null,null);
        assertThat(page.release()).isEqualTo("example-release");
        assertThat(page.filter()).isEmpty();
        assertThat(page.focus()).isEmpty();
        assertThat(page.studies()).hasSize(2);
        assertThat(page.studies().get(0).participant_count()).isEqualTo(1200);
        assertThat(page.studies().get(1).participant_count()).isEqualTo(1050);
        var t2d=service.summary(Map.of("summaryId","palette:measurement/FAST_GLUC_BLD"),List.of("MONDO:0005148"));
        assertThat(t2d.studies()).hasSize(2);
        assertThat(t2d.studies().getFirst().participant_count()).isEqualTo(480);
        var included=service.summary(Map.of("condition",Map.of("concept","MONDO:0005148","selection","INCLUDE")),null);
        assertThat(included.studies()).extracting(v -> v.participant_count().intValueExact()).containsExactly(90,80);
        assertThat(service.summary(Map.of("condition",Map.of("concept","MONDO:0005148","status","PRESENT","relationship","ONESELF")),List.of())).isEqualTo(included);
        Map<String, Object> conflictingFilter = Map.of(
                "condition",
                Map.of(
                        "concept", "MONDO:0005148",
                        "selection", "INCLUDE",
                        "status", "ABSENT"
                )
        );

        assertThatThrownBy(() -> service.summary(conflictingFilter, null))
                .isInstanceOf(ApiException.class);
        assertThat(included.summary().conditions()).hasSize(1);
        assertThat(included.summary().conditions().getFirst().studies())
                .extracting(v -> v.participant_count().intValueExact()).containsExactly(90,80);
        assertThat(t2d.terms()).containsKey("MONDO:0005148");
        assertThat(t2d.summary().measurements()).isNotEmpty();
        var json=JsonMapper.builder().build();
        var dir=Path.of("target/summary-contract");Files.createDirectories(dir);
        Files.writeString(dir.resolve("page-load.json"),json.writeValueAsString(page));
        Files.writeString(dir.resolve("t2d.json"),json.writeValueAsString(t2d));
        Files.writeString(dir.resolve("t2d-include.json"),json.writeValueAsString(included));
        assertThat(json.readTree(json.writeValueAsString(t2d)).has("records")).isFalse();
        for(var filter:List.of(Map.<String,Object>of(),Map.<String,Object>of("and",List.of()),
                Map.<String,Object>of("condition",Map.of("concept","MONDO:0005148","selection","EXCLUDE"))))
            assertThat(service.summary(filter,null)).isNull();
        assertThat(service.summary(null,List.of("MONDO:0005148"))).isNull();
    }
    @Test void servesSummaryWithoutBackendAndReturnsNullForUnmatchedFilters() throws Exception {
        try(var app=SpringApplication.run(BdcDpCohortBuilderApplication.class,"--server.port=0");
            var http=HttpClient.newHttpClient()) {
            int port=((WebServerApplicationContext)app).getWebServer().getPort();
            var json=JsonMapper.builder().build();
            for(String query:List.of("{ summary { release studies { participant_count } } }",
                    "{ summary(filter:null) { release } }")) {
                var body=call(http,json,port,query);
                assertThat(body.has("errors")).as(body.toString()).isFalse();
                assertThat(body.at("/data/summary/release").asText()).isEqualTo("example-release");
            }
            var failure=call(http,json,port,"{ summary(filter:{condition:{concept:\"MONDO:0005148\",selection:EXCLUDE}}) { release } }");
            assertThat(failure.has("errors")).as(failure.toString()).isFalse();
            assertThat(failure.at("/data/summary").isNull()).isTrue();
            var included=call(http,json,port,Map.of(
                    "query","query GetSummary($filter: SummaryFilterInput) { summary(filter:$filter) { studies { research_study participant_count } summary { demographics { id summarized_slot studies { research_study participant_count } values { id studies { research_study participant_count } sex race ethnicity } } } } }",
                    "variables",Map.of("filter",Map.of("condition",Map.of("concept","MONDO:0005148","selection","INCLUDE")))));
            assertThat(included.has("errors")).as(included.toString()).isFalse();
            assertThat(included.at("/data/summary/studies/0/participant_count").asInt()).isEqualTo(90);
            assertThat(included.at("/data/summary/studies/1/participant_count").asInt()).isEqualTo(80);
            for(String filter:List.of(
                    "{condition:{concept:\"HP:0000822\",selection:INCLUDE}}",
                    "{and:[{condition:{concept:\"MONDO:0005148\",selection:INCLUDE}}]}")) {
                var unsupported=call(http,json,port,"{ summary(filter:"+filter+") { release } }");
                assertThat(unsupported.has("errors")).as(unsupported.toString()).isFalse();
                assertThat(unsupported.at("/data/summary").isNull()).isTrue();
            }
            for(String removed:List.of("searchProbe","searchConditions","pageLoadSnapshot"))
                assertThat(call(http,json,port,"{ "+removed+" { __typename } }").has("errors")).isTrue();
            assertThat(app.containsBean("elasticsearchTransport")).isFalse();
            var t2d=call(http,json,port,"{ summary(filter:{summaryId:\"palette:measurement/FAST_GLUC_BLD\"},focus:[\"MONDO:0005148\"]) { studies { participant_count } terms summary { measurements { record_count studies { research_study participant_count } values { bin_low bin_high studies { research_study participant_count } } } } } }");
            assertThat(t2d.has("errors")).as(t2d.toString()).isFalse();
            assertThat(t2d.at("/data/summary/studies/0/participant_count").asInt()).isEqualTo(480);
            assertThat(call(http,json,port,"{ summary { records } }").has("errors")).isTrue();
        }
    }
    private com.fasterxml.jackson.databind.JsonNode call(HttpClient http,JsonMapper json,int port,String query) throws Exception {
        return call(http,json,port,Map.of("query",query));
    }
    private com.fasterxml.jackson.databind.JsonNode call(HttpClient http,JsonMapper json,int port,Map<String,Object> payload) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/cb/open/query"))
                .header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }
}
