package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.summary;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Locale;
import graphql.GraphQLContext;
import graphql.execution.CoercedVariables;
import graphql.language.Value;
import graphql.schema.*;
import org.springframework.lang.NonNull;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.graphql.execution.RuntimeWiringConfigurer;

@Configuration
public class SummaryScalarConfiguration {
    @Bean RuntimeWiringConfigurer summaryScalars() {
        return builder -> builder.scalar(number("Count", BigInteger.class)).scalar(number("Decimal", BigDecimal.class)).scalar(termDictionary());
    }
    private static GraphQLScalarType termDictionary() {
        return GraphQLScalarType.newScalar().name("TermDictionary")
                .coercing(new Coercing<>() {
                    @Override
                    public Object serialize(@org.jspecify.annotations.NonNull Object input, @org.jspecify.annotations.NonNull GraphQLContext context, @org.jspecify.annotations.NonNull Locale locale) {
                        if (!(input instanceof java.util.Map<?, ?> dictionary))
                            throw new CoercingSerializeException("Invalid term dictionary");
                        var result = new java.util.LinkedHashMap<String, Object>();
                        dictionary.forEach((key, value) -> {
                            if (!(key instanceof String curie) || !(value instanceof SummaryModels.SummaryTerm term))
                                throw new CoercingSerializeException("Invalid term dictionary entry");
                            var fields = new java.util.LinkedHashMap<String, Object>();
                            if (term.label() != null) fields.put("label", term.label());
                            if (term.vocabulary() != null) fields.put("vocabulary", term.vocabulary());
                            if (!term.parents().isEmpty()) fields.put("parents", term.parents());
                            result.put(curie, fields);
                        });
                        return result;
                    }

                    @Override
                    public Object parseValue(@org.jspecify.annotations.NonNull Object input, @org.jspecify.annotations.NonNull GraphQLContext context, @org.jspecify.annotations.NonNull Locale locale) {
                        throw new CoercingParseValueException("TermDictionary is output-only");
                    }

                    @Override
                    public Object parseLiteral(@org.jspecify.annotations.NonNull Value<?> input, @org.jspecify.annotations.NonNull CoercedVariables variables,
                                               @org.jspecify.annotations.NonNull GraphQLContext context, @org.jspecify.annotations.NonNull Locale locale) {
                        throw new CoercingParseLiteralException("TermDictionary is output-only");
                    }
                }).build();
    }
    private static GraphQLScalarType number(String name, Class<?> type) {
        return GraphQLScalarType.newScalar().name(name).coercing(new Coercing<>() {
            @Override
            public Object serialize(@NonNull Object value, @NonNull GraphQLContext context, @NonNull Locale locale) {
                if (!type.isInstance(value)) throw new CoercingSerializeException("Invalid " + name + " value");
                return value;
            }

            @Override
            public Object parseValue(@NonNull Object input, @NonNull GraphQLContext context, @NonNull Locale locale) {
                throw new CoercingParseValueException(name + " is output-only");
            }

            @Override
            public Object parseLiteral(@NonNull Value<?> input, @NonNull CoercedVariables variables,
                                       @NonNull GraphQLContext context, @NonNull Locale locale) {
                throw new CoercingParseLiteralException(name + " is output-only");
            }
        }).build();
    }
}
