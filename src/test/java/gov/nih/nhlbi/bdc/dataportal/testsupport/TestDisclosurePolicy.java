package gov.nih.nhlbi.bdc.dataportal.testsupport;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.policy.DisclosurePolicy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * A disclosure policy with min_count 1, for application tests whose fixtures have counts below the
 * real policy's threshold. Pass it to SpringApplication.run beside the application class. It lives
 * outside the application's package, so component scanning never picks it up; the application itself
 * has no setting that lowers min_count.
 */
@Configuration(proxyBeanMethods = false)
public class TestDisclosurePolicy {
    @Bean
    @Primary
    DisclosurePolicy minCountOneDisclosurePolicy() {
        return new DisclosurePolicy(1, 1);
    }
}
