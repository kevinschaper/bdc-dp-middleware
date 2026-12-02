package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("summary")
/** min_count is not a setting: it comes from the disclosure policy (DisclosurePolicy). */
public record SummaryProperties(String release) {
    public SummaryProperties {
        if (release == null || release.isBlank() || release.contains("${"))
            throw new IllegalArgumentException("SUMMARY_RELEASE must identify the immutable Elasticsearch data release.");
    }
}
