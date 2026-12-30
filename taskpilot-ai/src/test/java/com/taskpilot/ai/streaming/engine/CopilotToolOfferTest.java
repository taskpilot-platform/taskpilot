package com.taskpilot.ai.streaming.engine;

import com.taskpilot.ai.streaming.testutil.CopilotEngineRig;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.junit.jupiter.api.Test;

import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.GEMINI;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.GROQ;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.calls;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.fails;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.text;
import static org.assertj.core.api.Assertions.assertThat;

/** What a model is offered and told during a real turn. */
class CopilotToolOfferTest {

    private static JsonSchemaElement parameter(CopilotEngineRig rig, int request, String tool, String name) {
        return rig.requests.get(request).toolSpecifications().stream()
                .filter(specification -> specification.name().equals(tool))
                .map(ToolSpecification::parameters)
                .map(parameters -> parameters.properties().get(name))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void theToolSchemaFollowsTheProviderWhenAnotherModelTakesOver() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request -> "[]")
                .on(GROQ, fails("Tool call validation failed"))
                .on(GEMINI, text("Không có task quá hạn. Bạn có muốn xem dự án khác?"))
                .ask("Danh sách task quá hạn trong dự án 2");

        assertThat(rig.calledModels).containsExactly(GROQ, GEMINI);
        assertThat(parameter(rig, 0, "queryTasks", "searchTerm")).isInstanceOf(JsonAnyOfSchema.class);
        assertThat(parameter(rig, 1, "queryTasks", "searchTerm")).isInstanceOf(JsonStringSchema.class);
    }

    @Test
    void theModelWritingTheAnswerIsToldNotToHideMissingData() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request -> "{\"results\":{},\"errors\":{\"t\":\"projectId is required\"}}")
                .on(GROQ, calls("queryTasks", "{\"projectId\":\"2\"}"), text("Chưa đọc được danh sách task của dự án 2."))
                .ask("Danh sách task quá hạn trong dự án 2");

        assertThat(rig.finalAnswer()).contains("Chưa đọc được");
        assertThat(rig.systemPrompt(rig.requests.size() - 1)).contains("[INCOMPLETE TOOL DATA]");
    }
}
