package ru.akvine.zond.rules;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.*;

import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

final class EnterpriseSamples {
    private EnterpriseSamples() {}

    public static void verify(EnterpriseRule rule, String bad, String good) {
        assertThat(rule.checkContext(sample(bad))).singleElement().satisfies(v -> {
            assertThat(v.ruleCode()).isEqualTo(rule.code());
            assertThat(v.line()).isPositive();
            assertThat(v.confidence()).isEqualTo(rule.confidence());
            assertThat(v.message()).contains(rule.description());
        });
        assertThat(rule.checkContext(sample(good))).as("корректный вариант").isEmpty();
    }

    public static ScanContext sample(String text) {
        Map<String, String> javaFiles = new LinkedHashMap<>();
        List<ConfigFile> config = new ArrayList<>();
        List<TextFile> extra = new ArrayList<>();
        String files = text.startsWith("@@") ? text.substring(2) : "Sample.java\n" + text;
        for (String part : files.split("\n@@")) {
            int boundary = part.indexOf('\n');
            String name = part.substring(0, boundary);
            String content = part.substring(boundary + 1);
            if (content.isBlank()) {
                continue;
            }
            Path path = Path.of(name);
            if (name.endsWith(".java")) {
                javaFiles.put(name, content);
            } else if (name.endsWith(".properties")) {
                List<ConfigProperty> props = new ArrayList<>();
                for (String line : content.lines().toList()) {
                    String[] pair = line.split("=", 2);
                    props.add(new ConfigProperty(pair[0], pair[1], props.size() + 1));
                }
                config.add(new ConfigFile(path, props));
            } else {
                List<String> lines = content.lines().toList();
                extra.add(new TextFile(path, lines, TextFileType.of(path, lines).orElseThrow()));
            }
        }
        return new ScanContext(Path.of("."), RuleTests.project(javaFiles), config, extra);
    }
}
