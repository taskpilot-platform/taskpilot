package com.taskpilot.ai.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.ai.streaming.engine.DirectOpenAiModelClient;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks the tool schema each provider really receives, read from the HTTP body sent to a local server. */
class ProviderToolSchemasTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private final CompletableFuture<String> receivedBody = new CompletableFuture<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            receivedBody.complete(new String(exchange.getRequestBody().readAllBytes(), "UTF-8"));
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static List<ToolSpecification> facadeTools(String... names) {
        return Arrays.stream(TaskPilotAiTools.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class) && List.of(names).contains(method.getName()))
                .map(ToolSpecifications::toolSpecificationFrom)
                .toList();
    }

    private JsonNode sentParameters(String provider, String model, String toolName) throws Exception {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        AiModelConfig config = new AiModelConfig();
        ReflectionTestUtils.setField(config, "groqApiKey", "test-key");
        ReflectionTestUtils.setField(config, "groqBaseUrl", baseUrl);
        ReflectionTestUtils.setField(config, "openRouterApiKey", "test-key");
        ReflectionTestUtils.setField(config, "openRouterBaseUrl", baseUrl);
        ReflectionTestUtils.setField(config, "timeoutSeconds", 5);
        StreamingChatModel client = config.getOrCreateDynamicModel(provider, model, "reasoning");

        client.chat(ChatRequest.builder()
                .messages(UserMessage.from("test"))
                .toolSpecifications(ProviderToolSchemas.forProvider(provider, facadeTools(toolName)))
                .build(), new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String partialResponse) {
                    }

                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {
                    }

                    @Override
                    public void onError(Throwable error) {
                    }
                });

        JsonNode body = JSON.readTree(receivedBody.get(10, TimeUnit.SECONDS));
        return body.path("tools").get(0).path("function").path("parameters");
    }

    private static List<String> acceptedTypes(JsonNode property) {
        return property.path("anyOf").findValuesAsText("type");
    }

    @Test
    void groqReceivesNullableOptionalArgumentsBecauseItRejectsNullOtherwise() throws Exception {
        JsonNode parameters = sentParameters("GROQ", "openai/gpt-oss-120b", "createTask");

        assertThat(acceptedTypes(parameters.path("properties").path("dueDate"))).containsExactly("string", "null");
        assertThat(acceptedTypes(parameters.path("properties").path("projectId"))).containsExactly("integer", "null");
        assertThat(parameters.path("properties").path("labelIds").path("anyOf").toString())
                .contains("\"array\"").contains("\"integer\"").contains("\"null\"");
        assertThat(parameters.path("required")).isEmpty();
    }

    @Test
    void groqMayStateBacklogAsNullButMustNotForgetTheSprint() throws Exception {
        JsonNode parameters = sentParameters("GROQ", "openai/gpt-oss-120b", "assignTaskToSprint");

        assertThat(acceptedTypes(parameters.path("properties").path("sprintId"))).containsExactly("integer", "null");
        assertThat(parameters.path("properties").path("taskId").path("type").asText()).isEqualTo("integer");
        assertThat(parameters.path("required")).extracting(JsonNode::asText)
                .containsExactlyInAnyOrder("taskId", "sprintId", "expectedTaskVersion");
    }

    @Test
    void openRouterReceivesPlainTypes() throws Exception {
        JsonNode parameters = sentParameters("OPENROUTER", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free", "createTask");

        assertThat(parameters.toString()).doesNotContain("anyOf");
        assertThat(parameters.path("properties").path("projectId").path("type").asText()).isEqualTo("integer");
        assertThat(parameters.path("properties").path("dueDate").path("type").asText()).isEqualTo("string");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GEMINI", "OPENROUTER", "UNKNOWN"})
    void providersOtherThanGroqKeepTheDeclaredSpecifications(String provider) {
        List<ToolSpecification> declared = facadeTools("createTask", "queryTasks", "assignTaskToSprint");

        assertThat(ProviderToolSchemas.forProvider(provider, declared)).isEqualTo(declared);
    }

    @Test
    void directGemmaClientKeepsEveryDeclaredType() {
        DirectOpenAiModelClient client = new DirectOpenAiModelClient(JSON, null, null);
        ToolSpecification createTask = ProviderToolSchemas.forProvider("GEMINI", facadeTools("createTask")).getFirst();

        JsonNode properties = JSON.valueToTree(client.mapToolToOpenAi(createTask))
                .path("function").path("parameters").path("properties");

        assertThat(properties.path("projectId").path("type").asText()).isEqualTo("integer");
        assertThat(properties.path("labelIds").path("type").asText()).isEqualTo("array");
        assertThat(properties.path("labelIds").path("items").path("type").asText()).isEqualTo("integer");
    }

    @Test
    void directGemmaClientDoesNotTurnAlternativesIntoText() {
        DirectOpenAiModelClient client = new DirectOpenAiModelClient(JSON, null, null);

        Map<String, Object> schema = client.jsonSchemaElementToMap(JsonAnyOfSchema.builder()
                .description("Optional sprint")
                .anyOf(new JsonIntegerSchema(), new JsonNullSchema())
                .build());

        JsonNode json = JSON.valueToTree(schema);
        assertThat(json.has("type")).isFalse();
        assertThat(acceptedTypes(json)).containsExactly("integer", "null");
        assertThat(json.path("description").asText()).isEqualTo("Optional sprint");
    }
}
