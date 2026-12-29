package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.support.ApplicationEntrypoints;
import ru.akvine.zond.rules.support.UsageText;

import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class ReflectiveCallsPrecisionTest {
    private static final String DISPATCHER = """
            package sample;
            import java.lang.invoke.*;
            class Dispatch {
                static final String NAME = "submit";
                %s static void submit(int value) {}
                %s static void submit(String value) {}
                public static void main(String[] args) throws Throwable { %s }
            }
            """;

    public Map<String, String> application(String code) {
        return Map.of("Dispatch.java", code, "Marker.java", "@interface Marker {}");
    }

    public List<Integer> methods(String code) {
        return RuleTests.checkProject(new UnusedMethodRule(), application(code))
                .stream().map(Violation::line).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Dispatch.class.getDeclaredMethod(\"submit\", int.class);",
            "Dispatch.class.getDeclaredMethod(NAME, Integer.TYPE);",
            "Dispatch.class.getDeclaredMethod(\"sub\" + \"mit\", int.class);",
            "String n = \"submit\"; Dispatch.class.getDeclaredMethod(n, int.class);",
            "Class<?> owner = Dispatch.class; owner.getDeclaredMethod(\"submit\", int.class);",
            "Class.forName(\"sample.Dispatch\").getDeclaredMethod(\"submit\", int.class);",
            "Class<?> arg = int.class; Dispatch.class.getDeclaredMethod(\"submit\", arg);",
            "Class<?>[] sig = {int.class}; Dispatch.class.getDeclaredMethod(\"submit\", sig);",
            "Dispatch.class.getDeclaredMethod(\"submit\", new Class<?>[]{int.class});",
            "MethodHandles.lookup().findStatic(Dispatch.class, \"submit\", MethodType.methodType(void.class, int.class));",
            "MethodType t = MethodType.methodType(Void.TYPE, int.class); MethodHandles.lookup().findStatic(Dispatch.class, NAME, t);"
    })
    public void publicAndPrivateRulesUseTheSelectedOverload(String lookup) {
        String model = lookup.contains("NAME") ? DISPATCHER : DISPATCHER.replace("\"submit\";", "\"unrelated\";");
        assertThat(methods(model.formatted("public", "public", lookup))).containsExactly(6);
        assertThat(RuleTests.lines(new UnusedCodeRule(), model.formatted("private", "private", lookup)))
                .containsExactly(6);
    }

    @Test
    public void distinguishPackagesArrayDimensionsAndVarargs() {
        String model = """
                package sample;
                class Dispatch {
                    public static void submit(java.util.Date x) {}
                    public static void submit(java.sql.Date x) {}
                    public static void submit(int[] x) {}
                    public static void submit(String... x) {}
                    public static void main(String[] args) throws Exception {
                        Dispatch.class.getMethod("submit", java.util.Date.class);
                        Dispatch.class.getMethod("submit", String[].class);
                    }
                }
                """;
        assertThat(methods(model)).containsExactly(4, 5);
    }

    @Test
    public void mutableArgumentArrayDoesNotProvideAnExactSignature() {
        String lookup = """
                Class<?>[] signature = {int.class};
                if (args.length > 0) { signature[0] = String.class; }
                Dispatch.class.getDeclaredMethod(NAME, signature);
                """;
        assertThat(methods(DISPATCHER.formatted("public", "public", lookup))).isEmpty();
    }

    @Test
    public void reflectionFromAnotherFileMakesOnlyTheSelectedPrivateMethodLive() {
        List<SourceFile> project = RuleTests.project(Map.of(
                "Dispatch.java", DISPATCHER.formatted("private", "private", ""),
                "Registry.java", """
                        package sample;
                        class Registry {
                            public static void main(String[] args) throws Exception {
                                Dispatch.class.getDeclaredMethod("submit", String.class);
                            }
                        }
                        """));
        ApplicationEntrypoints.install(project);
        assertThat(project.stream().flatMap(source -> new UnusedCodeRule().check(source).stream()))
                .extracting(Violation::line).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "System.out.println(\"submit Request\");",
            "System.err.printf(\"%s\", \"submit Request\");",
            "System.out.print(String.format(\"%s\", \"submit Request\"));",
            "throw new IllegalArgumentException(\"submit Request\");",
            "assert args.length > 0 : \"submit Request\";",
            "java.util.Objects.requireNonNull(args, \"submit Request\");",
            "@SuppressWarnings(\"submit Request\") int id = 0;",
            "@Schema(description = \"submit Request\") String field = null;",
            "logger.info(\"submit Request\");"
    })
    public void diagnosticTextDoesNotRegisterAClassOrMethod(String diagnostic) {
        String model = """
                class Request {}
                class Dispatch {
                    public static void submit() {}
                    public static void main(String[] args) throws Exception {
                        %s
                    }
                }
                """;
        Map<String, String> files = application(model.formatted(diagnostic));
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files))
                .extracting(Violation::line).containsExactly(1);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .extracting(Violation::line).containsExactly(3);
        String active = model.formatted("Dispatch.class.getMethod(\"submit\"); new Request(); " + diagnostic);
        assertThat(RuleTests.checkProject(new UnusedClassRule(), application(active))).isEmpty();
        assertThat(methods(active)).isEmpty();
    }

    @Test
    public void retainsReflectionNestedInsideADiagnosticAndAnExpressionUsedBySpring() {
        String model = """
                class Dispatch {
                    public static void submit() {}
                    public static void inspect() {}
                    @PreAuthorize("@policy.inspect()") public void check() {}
                    public static void main(String[] args) throws Exception {
                        System.out.println(Dispatch.class.getMethod("submit"));
                    }
                }
                """;
        assertThat(methods(model)).isEmpty();
    }

    @Test
    public void readsTemplateReferencesAcrossBuffersAndIgnoresIrrelevantWords() throws IOException {
        UsageText words = new UsageText(Set.of(), Set.of("invoke", "ignored", "метод"), List.of());
        words.read(new StringReader(" ".repeat(8190) + "invoke " + "x".repeat(200_000) + "ignored data метод"));
        assertThat(words.contains("invoke", true)).isTrue();
        assertThat(words.contains("метод", true)).isTrue();
        assertThat(words.contains("ignored", true)).isFalse();
        assertThat(words.contains("data", true)).isFalse();
    }

    @Test
    public void preservesAReferenceInAnEvaluatedDefaultParameter() {
        assertThat(methods("""
                class Dispatch {
                    public static void submit() {}
                    public static void main(String[] args) {}
                    @GetMapping public void query(@RequestParam(defaultValue = "#{@bean.submit()}") int id) {}
                }
                """)).isEmpty();
    }
}
