package com.taskpilot.ai.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract between the wording of every tool parameter and the JSON schema that providers enforce.
 * Groq rejects a whole tool call when an argument breaks this schema, so wording and schema must agree.
 */
class ToolSchemaContractTest {

    /** Parameters the model may leave out although they matter: the tool answers with a form. */
    private static final Set<String> FORM_TRIGGERS = Set.of(
            "createTask.title", "createProject.projectName", "createSprint.projectId", "createSprint.name");

    private record ToolParameter(String tool, Parameter parameter, JsonSchemaElement schema, boolean required) {
        String id() {
            return tool + "." + parameter.getName();
        }

        String wording() {
            return parameter.getAnnotation(P.class).value();
        }

        boolean describedAsOptional() {
            return wording().startsWith("Optional");
        }
    }

    private static List<ToolParameter> toolParameters() {
        List<ToolParameter> result = new ArrayList<>();
        for (Method method : TaskPilotAiTools.class.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(Tool.class)) {
                continue;
            }
            ToolSpecification spec = ToolSpecifications.toolSpecificationFrom(method);
            for (Parameter parameter : method.getParameters()) {
                result.add(new ToolParameter(spec.name(), parameter,
                        spec.parameters().properties().get(parameter.getName()),
                        spec.parameters().required().contains(parameter.getName())));
            }
        }
        return result;
    }

    private static ToolSpecification specification(String toolName) {
        return Arrays.stream(TaskPilotAiTools.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class) && method.getName().equals(toolName))
                .map(ToolSpecifications::toolSpecificationFrom)
                .findFirst()
                .orElseThrow();
    }

    @Test
    void parametersTheModelMayLeaveOutAreNotRequiredBySchema() {
        assertThat(toolParameters())
                .filteredOn(p -> p.describedAsOptional() || FORM_TRIGGERS.contains(p.id()))
                .hasSizeGreaterThan(130)
                .filteredOn(ToolParameter::required)
                .extracting(ToolParameter::id)
                .isEmpty();
    }

    @Test
    void parametersTheToolNeedsStayRequiredBySchema() {
        assertThat(toolParameters())
                .filteredOn(p -> !p.describedAsOptional() && !FORM_TRIGGERS.contains(p.id()))
                .filteredOn(p -> !p.required())
                .extracting(ToolParameter::id)
                .isEmpty();
        assertThat(toolParameters())
                .filteredOn(p -> p.parameter().getName().equals("expectedTaskVersion"))
                .isNotEmpty()
                .allMatch(ToolParameter::required);
    }

    @Test
    void onlyPatchPayloadsAreDeclaredAsJsonObjects() {
        assertThat(toolParameters())
                .filteredOn(p -> p.schema() instanceof JsonObjectSchema)
                .extracting(p -> p.parameter().getName())
                .containsOnly("patchData");
    }

    @Test
    void createTaskDeclaresIdentifiersAndListsWithTheirRealTypes() {
        Map<String, JsonSchemaElement> properties = specification("createTask").parameters().properties();

        for (String id : List.of("projectId", "sprintId", "assigneeId", "parentId")) {
            assertThat(properties.get(id)).as(id).isInstanceOf(JsonIntegerSchema.class);
        }
        for (String ids : List.of("labelIds", "requiredSkillIds")) {
            assertThat(properties.get(ids)).as(ids).isInstanceOfSatisfying(JsonArraySchema.class,
                    array -> assertThat(array.items()).isInstanceOf(JsonIntegerSchema.class));
        }
    }
}
