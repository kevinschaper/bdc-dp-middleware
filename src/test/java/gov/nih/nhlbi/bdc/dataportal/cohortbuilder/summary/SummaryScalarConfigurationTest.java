package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import graphql.GraphQLContext;
import graphql.execution.CoercedVariables;
import graphql.language.StringValue;
import graphql.schema.Coercing;
import graphql.schema.CoercingParseLiteralException;
import graphql.schema.CoercingParseValueException;
import graphql.schema.CoercingSerializeException;
import graphql.schema.idl.RuntimeWiring;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SummaryScalarConfigurationTest {
    private final GraphQLContext context = GraphQLContext.newContext().build();
    private final Locale locale = Locale.ROOT;

    private Coercing<?, ?> scalar(String name) {
        var builder = RuntimeWiring.newRuntimeWiring();
        new SummaryScalarConfiguration().summaryScalars().configure(builder);
        return builder.build().getScalars().get(name).getCoercing();
    }

    @Test void preservesCountAndDecimalPrecision() {
        var count = new BigInteger("9007199254740993123456789");
        var decimal = new BigDecimal("0.12345678901234567890123456789");
        assertThat(scalar("Count").serialize(count, context, locale)).isEqualTo(count);
        assertThat(scalar("Decimal").serialize(decimal, context, locale)).isEqualTo(decimal);
    }

    @Test void rejectsWrongNumericTypesRatherThanSilentlyRounding() {
        for (var value : List.of("12", 12, 12.5, BigDecimal.ONE)) {
            assertThatThrownBy(() -> scalar("Count").serialize(value, context, locale))
                    .isInstanceOf(CoercingSerializeException.class).hasMessageContaining("Count");
        }
        for (var value : List.of("12.5", 12, 12.5, BigInteger.ONE)) {
            assertThatThrownBy(() -> scalar("Decimal").serialize(value, context, locale))
                    .isInstanceOf(CoercingSerializeException.class).hasMessageContaining("Decimal");
        }
    }

    @Test void allSummaryScalarsRejectVariablesAndLiteralsAsOutputOnly() {
        for (String name : List.of("Count", "Decimal", "TermDictionary")) {
            var coercing = scalar(name);
            assertThatThrownBy(() -> coercing.parseValue("1", context, locale))
                    .isInstanceOf(CoercingParseValueException.class).hasMessageContaining("output-only");
            assertThatThrownBy(() -> coercing.parseLiteral(StringValue.newStringValue("1").build(),
                    CoercedVariables.emptyVariables(), context, locale))
                    .isInstanceOf(CoercingParseLiteralException.class).hasMessageContaining("output-only");
        }
    }

    @Test void serializesDictionaryMetadataAndOmitsAbsentFieldsAndRedundantCurie() {
        var full = new SummaryModels.SummaryTerm("MONDO:1", "Example", "MONDO", List.of("MONDO:0"));
        var empty = new SummaryModels.SummaryTerm("MONDO:2", null, null, null);
        var result = scalar("TermDictionary").serialize(Map.of("MONDO:1", full, "MONDO:2", empty), context, locale);
        assertThat(result).isEqualTo(Map.of(
                "MONDO:1", Map.of("label", "Example", "vocabulary", "MONDO", "parents", List.of("MONDO:0")),
                "MONDO:2", Map.of()));
        assertThat(scalar("TermDictionary").serialize(Map.of(), context, locale)).isEqualTo(Map.of());
    }

    @Test void rejectsMalformedDictionaryAndEntries() {
        var term = new SummaryModels.SummaryTerm(null, "Example", null, null);
        for (Object value : List.of("not a dictionary", Map.of(1, term), Map.of("MONDO:1", "not a term"))) {
            assertThatThrownBy(() -> scalar("TermDictionary").serialize(value, context, locale))
                    .isInstanceOf(CoercingSerializeException.class);
        }
    }
}
