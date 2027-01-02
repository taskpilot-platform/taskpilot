package com.taskpilot.ai.context;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The ids that earlier turns of a chat worked with. Tool results are not kept in the chat memory, so after "summarise the
 * sprint meeting" a follow-up such as "create tasks from that meeting" would leave the model without the meeting's id.
 * The ids are stored at the end of the answer and return in the system context of the next turn, whichever model takes it.
 * Keep only numeric references. A lookup by name can return the resolved id in its result.
 */
public final class EarlierRecords {

    private static final int MOST = 8;
    private static final String OPEN = "\n\n[[records ";
    private static final String CLOSE = "]]";
    private static final String RULES = "[TASKPILOT TOOL WORKFLOW RULES]";
    private static final ObjectMapper JSON = new ObjectMapper();

    private EarlierRecords() {
    }

    /**
     * @param toolCalls the calls of one turn as they are logged, each with its "arguments"
     * @return what to append to the stored answer, or nothing when the calls named no record
     */
    public static String mark(Object toolCalls) {
        Set<String> ids = new LinkedHashSet<>();
        if (toolCalls instanceof Collection<?> calls) {
            for (Object call : calls) {
                if (call instanceof Map<?, ?> fields && fields.get("arguments") instanceof String arguments) {
                    try {
                        String result = fields.get("result") instanceof String text ? text.strip() : "";
                        if (result.startsWith("Tool execution failed:") || result.startsWith("Not run:")) {
                            continue;
                        }
                        JsonNode resolved = result.startsWith("{") && result.endsWith("}") ? JSON.readTree(result) : null;
                        if (resolved != null && resolved.path("notRun").asBoolean()) {
                            continue;
                        }
                        collect(JSON.readTree(arguments), ids);
                        // A ranking lists many people. Only its subject belongs in the next turn's context.
                        if (resolved != null && resolved.path("candidates").isArray()
                                && ("recommendTaskAssignmentCandidates".equals(fields.get("name"))
                                || "recommendAssignmentCandidates".equals(fields.get("name")))) {
                            collect(JSON.createObjectNode().put("projectId", resolved.path("projectId").asText())
                                    .put("taskId", resolved.path("taskId").asText()), ids);
                        }
                    } catch (JsonProcessingException e) {
                        // Arguments no tool could read name no record either
                    }
                }
            }
        }
        List<String> newest = new ArrayList<>(ids).reversed();
        return ids.isEmpty() ? "" : OPEN + String.join(" ", newest.subList(0, Math.min(MOST, newest.size()))) + CLOSE;
    }

    private static void collect(JsonNode node, Set<String> ids) {
        node.fields().forEachRemaining(field -> {
            String value = field.getValue().asText();
            if (field.getKey().matches("[a-zA-Z]{1,38}Id") && value.matches("\\d{1,18}")) {
                String id = field.getKey() + "=" + value;
                ids.remove(id);
                ids.add(id);
            } else {
                collect(field.getValue(), ids);
            }
        });
    }

    /** Newest first, without repeats. */
    public static List<String> in(List<ChatMessage> history) {
        Set<String> ids = new LinkedHashSet<>();
        for (ChatMessage message : history.reversed()) {
            if (message instanceof AiMessage answer && marked(answer.text())) {
                String text = answer.text();
                String stored = text.substring(text.lastIndexOf(OPEN) + OPEN.length(), text.length() - CLOSE.length());
                Arrays.stream(stored.split(" ")).filter(id -> id.matches("[a-zA-Z]{1,38}Id=\\d{1,18}")).forEach(ids::add);
            }
        }
        return ids.stream().limit(MOST).toList();
    }

    /** The history as people wrote and read it. */
    public static List<ChatMessage> strip(List<ChatMessage> history) {
        return history.stream().map(message -> message instanceof AiMessage answer && marked(answer.text())
                ? AiMessage.from(answer.text().substring(0, answer.text().lastIndexOf(OPEN))) : message).toList();
    }

    public static String addTo(String systemPrompt, List<String> ids) {
        if (ids.isEmpty()) {
            return systemPrompt;
        }
        String line = "- Records used earlier in this chat, newest first: " + String.join(", ", ids)
                + ". Words such as \"this task\", \"that meeting\", \"việc này\" or \"cuộc họp đó\" mean them. Use these ids.\n\n";
        int end = systemPrompt.indexOf(RULES);
        return end < 0 ? systemPrompt + "\n" + line
                : systemPrompt.substring(0, end).stripTrailing() + "\n" + line + systemPrompt.substring(end);
    }

    private static boolean marked(String text) {
        return text != null && text.endsWith(CLOSE) && text.contains(OPEN);
    }
}
