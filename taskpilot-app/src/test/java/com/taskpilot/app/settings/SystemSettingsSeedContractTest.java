package com.taskpilot.app.settings;

import com.taskpilot.ai.heuristic.HeuristicConfigParser;
import com.taskpilot.ai.heuristic.HeuristicConfigProvider;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.ai.routing.CandidateChainBuilder;
import com.taskpilot.ai.routing.CopilotRoutingProperties;
import com.taskpilot.ai.routing.ModelCandidate;
import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class SystemSettingsSeedContractTest {

    // Settings that MUST be seeded in db/reconciled/V*.sql for a fresh database to function.
    private static final Set<String> REQUIRED_SEEDED_KEYS = Set.of(
            "heuristic.weights"
    );

    // Optional settings that have explicit, tested fallback defaults in code when absent/empty:
    // - ai.model_priority -> CandidateChainBuilder builds DEFAULT_CHAIN from application.yml
    // - heuristic.normalization -> HeuristicConfigParser.defaultNormalizationByMode() (BENCHMARK_BENEFIT)
    // - heuristic.current_mode -> HeuristicConfigProvider.DEFAULT_MODE ("BALANCED")
    private static final Set<String> OPTIONAL_WITH_DEFAULT_KEYS = Set.of(
            "ai.model_priority",
            "heuristic.normalization",
            "heuristic.current_mode"
    );

    private static Path resolveReconciledDir() {
        List<Path> candidates = List.of(
                Path.of("src/main/resources/db/reconciled"),
                Path.of("taskpilot-app/src/main/resources/db/reconciled")
        );
        for (Path p : candidates) {
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        throw new IllegalStateException("Cannot locate db/reconciled directory");
    }

    @Test
    void reconciledMigrationsSeedAllRequiredSystemSettings() throws IOException {
        Path dir = resolveReconciledDir();
        Pattern insertPattern = Pattern.compile(
                "INSERT\\s+INTO\\s+(?:public\\.)?system_settings\\s*\\([^)]*\\)\\s*VALUES\\s*\\(\\s*'([^']+)'",
                Pattern.CASE_INSENSITIVE
        );

        Set<String> seededKeys = new HashSet<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path sqlFile : files.filter(f -> f.getFileName().toString().matches("V\\d+__.*\\.sql")).toList()) {
                String content = Files.readString(sqlFile, StandardCharsets.UTF_8);
                Matcher matcher = insertPattern.matcher(content);
                while (matcher.find()) {
                    seededKeys.add(matcher.group(1));
                }
            }
        }

        assertThat(seededKeys)
                .as("Required settings must be seeded in db/reconciled/V*.sql")
                .containsAll(REQUIRED_SEEDED_KEYS);

        // Ensure our contract cleanly partitions required vs optional keys with zero overlap.
        assertThat(REQUIRED_SEEDED_KEYS).doesNotContainAnyElementsOf(OPTIONAL_WITH_DEFAULT_KEYS);
    }

    @Test
    void optionalSettingsHaveDeterministicDocumentedDefaultsWhenAbsentOrEmpty() {
        SystemSettingPort emptyPort = key -> Optional.empty();
        HeuristicConfigProvider provider = new HeuristicConfigProvider(emptyPort);

        assertThat(provider.getCurrentMode()).isEqualTo("BALANCED");
        assertThat(HeuristicConfigParser.defaultNormalizationByMode().get("BALANCED").fit())
                .isEqualTo(HeuristicNormalization.BENCHMARK_BENEFIT);

        CopilotRoutingProperties props = new CopilotRoutingProperties();
        props.setVerifiedModels(List.of(
                new CopilotRoutingProperties.VerifiedModel("GROQ", "openai/gpt-oss-120b", true, "probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.5-flash", true, "probe")
        ));
        CandidateChainBuilder.ProviderSlots slots = new CandidateChainBuilder.ProviderSlots(
                true, "openai/gpt-oss-120b", true, List.of("gemini-3.5-flash"), false, false, List.of());

        List<ModelCandidate> whenAbsent = new CandidateChainBuilder(emptyPort, null, props).build(true, slots);
        SystemSettingPort emptyModelsPort = key -> Optional.of(Map.of("models", List.of()));
        List<ModelCandidate> whenEmpty = new CandidateChainBuilder(emptyModelsPort, null, props).build(true, slots);

        assertThat(whenAbsent).extracting(ModelCandidate::label)
                .containsExactly("GROQ:openai/gpt-oss-120b", "GEMINI:gemini-3.5-flash");
        assertThat(whenEmpty).extracting(ModelCandidate::label)
                .containsExactly("GROQ:openai/gpt-oss-120b", "GEMINI:gemini-3.5-flash");
    }
}
