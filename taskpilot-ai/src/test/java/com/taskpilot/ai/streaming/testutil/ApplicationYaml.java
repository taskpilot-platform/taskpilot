package com.taskpilot.ai.streaming.testutil;

import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/** Reads the values the application ships with, so tests exercise the real configuration instead of a copy. */
public final class ApplicationYaml {

    private static final StandardEnvironment ENVIRONMENT = load();

    private ApplicationYaml() {
    }

    public static String value(String key) {
        return ENVIRONMENT.getRequiredProperty(key);
    }

    private static StandardEnvironment load() {
        Path yaml = Stream.of("taskpilot-app/src/main/resources/application.yml",
                        "../taskpilot-app/src/main/resources/application.yml")
                .map(Path::of)
                .filter(Files::exists)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Cannot locate the application.yml of taskpilot-app"));
        StandardEnvironment environment = new StandardEnvironment();
        try {
            for (PropertySource<?> source : new YamlPropertySourceLoader().load("application", new FileSystemResource(yaml))) {
                environment.getPropertySources().addLast(source);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return environment;
    }
}
