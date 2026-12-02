package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.policy;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Loads the packaged disclosure policy once, at startup. */
@Configuration(proxyBeanMethods = false)
public class DisclosurePolicyConfiguration {
    @Bean
    DisclosurePolicy disclosurePolicy() {
        return DisclosurePolicy.load();
    }
}
