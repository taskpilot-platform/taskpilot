package com.taskpilot.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.contracts.workspace.meeting.AudioTranscriptionPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Transcribes meeting audio/video clips via Groq's OpenAI-compatible Whisper endpoint,
 * supporting Vietnamese, English, and bilingual auto-detection with multi-key 429 rotation.
 */
@Slf4j
@Service
public class GroqAudioTranscriptionService implements AudioTranscriptionPort {

    private static final long COOLDOWN_MS = 10L * 60L * 1000L;
    private static final Map<String, Long> COOLDOWN_UNTIL_BY_KEY = new ConcurrentHashMap<>();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);

    private final String baseUrl;
    private final String whisperModel;
    private final List<String> apiKeys;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final AtomicInteger nextStartIndex = new AtomicInteger();

    public GroqAudioTranscriptionService(
            @Value("${ai.groq.api-key:}") String groqApiKey,
            @Value("${ai.groq.api-keys:}") String groqApiKeys,
            @Value("${ai.groq.base-url:https://api.groq.com/openai/v1}") String baseUrl,
            @Value("${ai.groq.whisper-model:whisper-large-v3-turbo}") String whisperModel,
            ObjectMapper objectMapper) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.whisperModel = whisperModel;
        this.apiKeys = parseKeys(groqApiKey, groqApiKeys);
        this.objectMapper = objectMapper.copy().findAndRegisterModules();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    @Override
    public TranscriptionResult transcribe(byte[] audioBytes, String fileName, String contentType, String languageHint) {
        if (audioBytes == null || audioBytes.length == 0) {
            throw new IllegalArgumentException("Audio payload cannot be empty");
        }
        if (apiKeys.isEmpty()) {
            throw new IllegalStateException("GROQ_AUDIO_NOT_CONFIGURED");
        }

        String normalizedLang = normalizeLanguageHint(languageHint);
        String safeFileName = (fileName != null && !fileName.isBlank()) ? fileName : "meeting-audio.webm";
        String safeContentType = (contentType != null && !contentType.isBlank()) ? contentType : "audio/webm";
        String boundary = "----TaskPilotWhisper" + UUID.randomUUID().toString().replace("-", "");
        byte[] multipartBody = buildMultipartBody(boundary, audioBytes, safeFileName, safeContentType, normalizedLang);

        int total = apiKeys.size();
        int start = Math.floorMod(nextStartIndex.getAndIncrement(), total);
        long now = System.currentTimeMillis();
        Exception lastError = null;

        for (int offset = 0; offset < total; offset++) {
            String apiKey = apiKeys.get(Math.floorMod(start + offset, total));
            Long cooldownUntil = COOLDOWN_UNTIL_BY_KEY.get(apiKey);
            if (cooldownUntil != null && cooldownUntil > now) {
                continue;
            }

            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/audio/transcriptions"))
                        .timeout(REQUEST_TIMEOUT)
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 429) {
                    COOLDOWN_UNTIL_BY_KEY.put(apiKey, System.currentTimeMillis() + COOLDOWN_MS);
                    log.warn("[GroqWhisper] Key hit 429 rate limit, rotating to next key");
                    continue;
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("Groq Whisper HTTP " + response.statusCode() + ": " + response.body());
                }

                return parseWhisperResponse(response.body(), normalizedLang);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Audio transcription interrupted", e);
            } catch (Exception e) {
                lastError = e;
                log.warn("[GroqWhisper] Attempt failed: {}", e.getMessage());
            }
        }

        throw new IllegalStateException(
                "Unable to complete Groq Whisper transcription across configured keys", lastError);
    }

    private byte[] buildMultipartBody(
            String boundary,
            byte[] audioBytes,
            String fileName,
            String contentType,
            String normalizedLang) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeFormField(out, boundary, "model", whisperModel);
            writeFormField(out, boundary, "response_format", "verbose_json");
            if (normalizedLang != null) {
                writeFormField(out, boundary, "language", normalizedLang);
            }
            writeFormField(
                    out,
                    boundary,
                    "prompt",
                    "TaskPilot engineering standup meeting in Vietnamese and English (Tiếng Việt & English). "
                            + "Preserve technical terms like Sprint, Backlog, Task, LiveKit, API, Deploy.");

            String cleanName = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
            String fileHeader = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"" + cleanName + "\"\r\n"
                    + "Content-Type: " + contentType + "\r\n\r\n";
            out.write(fileHeader.getBytes(StandardCharsets.UTF_8));
            out.write(audioBytes);
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to build multipart body for audio transcription", e);
        }
    }

    private void writeFormField(ByteArrayOutputStream out, String boundary, String name, String value)
            throws IOException {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        out.write(part.getBytes(StandardCharsets.UTF_8));
    }

    private TranscriptionResult parseWhisperResponse(String json, String fallbackLanguage) throws IOException {
        JsonNode root = objectMapper.readTree(json);
        String text = root.path("text").asText("").trim();
        String detectedLanguage = root.path("language").asText("");
        String resolvedLanguage = normalizeLanguageHint(detectedLanguage);
        if (resolvedLanguage == null) {
            resolvedLanguage = fallbackLanguage != null ? fallbackLanguage : "auto";
        }

        List<TranscriptionSegment> segments = new ArrayList<>();
        JsonNode segmentsNode = root.path("segments");
        if (segmentsNode.isArray()) {
            for (JsonNode node : segmentsNode) {
                String segText = node.path("text").asText("").trim();
                if (segText.isEmpty()) {
                    continue;
                }
                int startSec = (int) Math.max(0, Math.round(node.path("start").asDouble(0)));
                int endSec = (int) Math.max(startSec, Math.round(node.path("end").asDouble(startSec)));
                segments.add(new TranscriptionSegment(startSec, endSec, segText));
            }
        }
        if (segments.isEmpty() && !text.isEmpty()) {
            segments.add(new TranscriptionSegment(0, 0, text));
        }
        return new TranscriptionResult(text, resolvedLanguage, segments);
    }

    private static String normalizeLanguageHint(String hint) {
        if (hint == null || hint.isBlank()) {
            return null;
        }
        String lower = hint.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("auto") || lower.equals("bilingual")) {
            return null;
        }
        if (lower.startsWith("vi") || lower.contains("viet")) {
            return "vi";
        }
        if (lower.startsWith("en") || lower.contains("eng")) {
            return "en";
        }
        return null;
    }

    private static List<String> parseKeys(String singleKey, String multiKeys) {
        Set<String> resolved = new LinkedHashSet<>();
        if (multiKeys != null && !multiKeys.isBlank()) {
            for (String token : multiKeys.split(",")) {
                if (!token.trim().isEmpty()) {
                    resolved.add(token.trim());
                }
            }
        }
        if (singleKey != null && !singleKey.trim().isEmpty()) {
            resolved.add(singleKey.trim());
        }
        return List.copyOf(resolved);
    }
}
