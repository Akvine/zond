package ru.akvine.zond.rules.examples;

import java.util.List;
import java.util.Map;

public final class JavaApiExamples {
    private JavaApiExamples() {
    }

    public static List<RuleExample> cases() {
        String gradle = """
                plugins { id 'java' }
                compileJava {
                    options.release = 11
                }
                """;
        String path = "src/main/java/app/Report.java";
        String source = """
                package app;
                import java.util.List;
                public class Report {
                    public List<String> sorted(List<String> input) {
                        return input.stream().sorted().toList();
                    }
                }
                """;
        return List.of(
                RuleExample.method(1291, "String label(int count)", "return count;", "return Integer.toString(count);"),
                RuleExample.method(1292, "String first(java.util.List<String> values)",
                        "return values.get(0L);", "return values.get(0);"),
                new RuleExample(1293, Map.of("build.gradle", gradle, path, source),
                        Map.of("build.gradle", gradle, path,
                                source.replace("toList()", "collect(java.util.stream.Collectors.toList())"))),
                RuleExample.method(1304, "int choose(java.util.Random random)",
                        "return random.nextInt(8, 8);",
                        "return random.nextInt(1, 9);"));
    }
}
