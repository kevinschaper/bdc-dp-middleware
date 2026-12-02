package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.policy;

import java.io.IOException;
import java.io.InputStream;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The values the service takes from the disclosure policy (policy/disclosure-policy.yaml), which is
 * packaged into the jar at build time. The policy is the only source: there is no setting that
 * overrides it, so a different threshold means a reviewed policy change and a new build.
 */
public record DisclosurePolicy(int policyVersion, int minCount) {

    /** Where the build packages the policy (pom.xml resources). */
    public static final String RESOURCE = "policy/disclosure-policy.yaml";
    /** schema/policy.yaml's minimum for counting.min_count; a policy below it is never loaded. */
    public static final int MIN_COUNT_FLOOR = 10;

    public DisclosurePolicy {
        if (policyVersion < 1)
            throw new IllegalArgumentException("Disclosure policy_version must be at least 1.");
        if (minCount < 1)
            throw new IllegalArgumentException("Disclosure counting.min_count must be at least 1.");
    }

    /** The packaged policy. Fails startup if it is missing, malformed or below the schema's floor. */
    public static DisclosurePolicy load() {
        try (InputStream in = DisclosurePolicy.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null)
                throw new IllegalStateException(RESOURCE + " is not on the classpath; the build packages it from policy/.");
            return read(in);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + RESOURCE + ".", e);
        }
    }

    /** A policy document, held to the same floor as the policy schema. */
    static DisclosurePolicy read(InputStream in) {
        JsonNode policy = YAMLMapper.builder().build().readTree(in);
        int version = integer(policy.path("policy_version"), "policy_version");
        int minCount = integer(policy.path("counting").path("min_count"), "counting.min_count");
        if (minCount < MIN_COUNT_FLOOR)
            throw new IllegalStateException("Disclosure counting.min_count " + minCount + " is below the policy schema's floor of "
                    + MIN_COUNT_FLOOR + ".");
        return new DisclosurePolicy(version, minCount);
    }

    private static int integer(JsonNode node, String field) {
        if (!node.isIntegralNumber() || !node.canConvertToInt())
            throw new IllegalStateException("Disclosure policy " + field + " must be an integer.");
        return node.intValue();
    }
}
