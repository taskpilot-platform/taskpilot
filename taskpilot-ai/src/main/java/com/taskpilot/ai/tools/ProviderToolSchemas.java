package com.taskpilot.ai.tools;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;

import java.util.List;
import java.util.Set;

/**
 * Adapts tool schemas to the argument validation a provider performs on its side.
 *
 * <p>Groq checks tool arguments against the declared schema and fails the whole response when an optional
 * argument arrives as {@code null}, which its models send regularly. The other providers hand such arguments
 * through and differ in the schema keywords they support, so they keep the plain declaration.</p>
 */
public final class ProviderToolSchemas {

    private static final String GROQ = "GROQ";

    /** Required arguments whose null carries a meaning the model has to state: here, "move to the backlog". */
    private static final Set<String> REQUIRED_BUT_NULLABLE = Set.of("assignTaskToSprint.sprintId");

    private ProviderToolSchemas() {
    }

    public static List<ToolSpecification> forProvider(String provider, List<ToolSpecification> specifications) {
        if (specifications == null || !GROQ.equalsIgnoreCase(provider)) {
            return specifications;
        }
        return specifications.stream().map(ProviderToolSchemas::acceptNullWhereAllowed).toList();
    }

    private static ToolSpecification acceptNullWhereAllowed(ToolSpecification specification) {
        JsonObjectSchema declared = specification.parameters();
        if (declared == null || declared.properties() == null) {
            return specification;
        }
        JsonObjectSchema.Builder parameters = JsonObjectSchema.builder().required(declared.required());
        declared.properties().forEach((name, schema) -> parameters.addProperty(name,
                acceptsNull(specification.name(), name, declared) ? orNull(schema) : schema));
        return ToolSpecification.builder()
                .name(specification.name())
                .description(specification.description())
                .parameters(parameters.build())
                .build();
    }

    private static boolean acceptsNull(String tool, String parameter, JsonObjectSchema declared) {
        return declared.required() == null || !declared.required().contains(parameter) || nullHasMeaning(tool, parameter);
    }

    /** True for a required argument that may be null on purpose, as opposed to one the model forgot. */
    public static boolean nullHasMeaning(String tool, String parameter) {
        return REQUIRED_BUT_NULLABLE.contains(tool + "." + parameter);
    }

    private static JsonSchemaElement orNull(JsonSchemaElement schema) {
        return JsonAnyOfSchema.builder()
                .description(schema.description())
                .anyOf(schema, new JsonNullSchema())
                .build();
    }
}
