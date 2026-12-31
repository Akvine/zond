package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class InitializerFlowPrecisionTest {
    public record Route(String declaration, String execute) {}

    public static List<Route> routes() {
        return List.of(
                new Route("public Work() { CALL; }", "new Work();"),
                new Route("public Work() { this(CALL); } public Work(int value) {}", "new Work();"),
                new Route("private final int size = CALL;", "new Work();"),
                new Route("static { CALL; }", "new Work();"),
                new Route("{ CALL; }", "new Work();"),
                new Route("private final Runnable task = () -> CALL;", "new Work().task.run();"),
                new Route("public record Job(int id) { public Job { CALL; } }", "new Work.Job(1);"),
                new Route("public enum Mode { ONE(CALL); private Mode(int id) {} }", "Work.Mode.valueOf(\"ONE\");"));
    }

    @Test
    public void checksBothGuardOutcomesWithMethodAndInitializerCalls(@TempDir Path temp) throws Exception {
        Map<String, String> programs = new LinkedHashMap<>();
        for (Route route : routes()) {
            for (boolean active : List.of(true, false)) {
                String type = "Case" + programs.size();
                String call = "pass(Optional.empty(), \"bad\", " + active + ")";
                String source = """
                        package guards;
                        import java.util.Optional;
                        public class %s {
                            public static class Work {
                                private static int read(Optional<Integer> maybe, String text, boolean use) {
                                    if (!use) { return 0; }
                                    return numeric ? Integer.parseInt(text) : maybe.get();
                                }
                                private static int pass(Optional<Integer> input, String text, boolean use) {
                                    return read(input, text, use);
                                }
                                public static int second() { return read(Optional.of(3), "45", true); }
                                %s
                            }
                            public static boolean numeric;
                            public static void run(boolean parse) {
                                numeric = parse;
                                %s
                                Work.second();
                            }
                        }
                        """.formatted(type, route.declaration().replace("CALL", call), route.execute());
                programs.put("guards/" + type + ".java", source);
            }
        }
        List<SourceFile> files = RuleTests.project(programs);
        Set<String> numeric = new UnhandledNumberFormatRule().checkProject(files).stream()
                .map(item -> item.file().getFileName().toString()).collect(Collectors.toSet());
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, programs)) {
            for (SourceFile file : files) {
                String name = file.unit().getType(0).getNameAsString();
                boolean optional = !new OptionalMisuseRule().check(file).isEmpty();
                String qualified = "guards." + name;
                assertThat(optional).as(name + " Optional").isEqualTo(fails(compiled, qualified, false));
                assertThat(numeric.contains(name + ".java")).as(name + " parseInt")
                        .isEqualTo(fails(compiled, qualified, true));
            }
        }
    }

    public static boolean fails(URLClassLoader compiled, String name, boolean numeric) throws Exception {
        // Каждая проверка требует свежего состояния статических инициализаторов.
        try (URLClassLoader execution = new URLClassLoader(compiled.getURLs(), compiled.getParent())) {
            execution.loadClass(name).getMethod("run", boolean.class).invoke(null, numeric);
            return false;
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof ExceptionInInitializerError) {
                cause = cause.getCause();
            }
            assertThat(cause).isInstanceOf(numeric ? NumberFormatException.class : NoSuchElementException.class);
            return true;
        }
    }

    @Test
    public void replaysTheArgumentReachingLogbackWithoutDisclosingIt(@TempDir Path temp) throws Exception {
        String source = """
                import org.slf4j.Logger;
                public class DisclosureProbe {
                    private static Logger log;
                    private static String password = "first-marker";
                    private static String email = "second-marker";
                    public static class Config {
                        public static final String pass = password;
                        public static final String owner = email;
                        public static final String label = "***";
                    }
                    public static class Work {
                        public Work() { announce(Config.pass, true); }
                        private final int state = report(DisclosureProbe.Config.owner);
                        static { hidden(Config.pass, false); }
                        { masked(Config.label); }
                    }
                    private static int announce(String text, boolean use) {
                        if (use) { log.info("begin {}", text); }
                        return 1;
                    }
                    private static int report(String text) {
                        log.info("end {}", text);
                        return 2;
                    }
                    private static void hidden(String text, boolean use) {
                        if (use) { log.info("hidden {}", text); }
                    }
                    private static void masked(String text) {
                        log.info("safe {}", text);
                    }
                    public static void run(Logger target) {
                        log = target;
                        new Work();
                    }
                }
                """;
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, source,
                (type, logger) -> type.getMethod("run", org.slf4j.Logger.class).invoke(null, logger));
        assertThat(events).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("end second-marker", "safe ***", "begin first-marker");
        Map<String, String> files = Map.of("DisclosureProbe.java", source);
        assertThat(RuleTests.checkProject(new SensitiveDataLoggingRule(), files))
                .singleElement().satisfies(item -> {
                    assertThat(item.line()).isEqualTo(12);
                    assertThat(item.reportMessage()).doesNotContain("first-marker");
                });
        assertThat(RuleTests.checkProject(new PersonalDataLoggingRule(), files))
                .singleElement().satisfies(item -> {
                    assertThat(item.line()).isEqualTo(13);
                    assertThat(item.reportMessage()).doesNotContain("second-marker");
                });
    }

    @Test
    public void followsOnlySelectedLiteralThroughConstructorArguments(@TempDir Path temp) {
        String source = """
                public class Profile {
                    private static String source;
                    public Profile() { route(source, "Cloud" + "Carpet" + "9437!", true); }
                    private final int number = contact(source, String.join("", "+7", "926", "000", "7483"));
                    static { ignored("CloudCarpet9437!", source, true); }
                    { ignored(source, "CloudCarpet9437!", false); }
                    private static void route(String first, String second, boolean copy) {
                        if (!copy) { return; }
                        String password = second;
                    }
                    private static int contact(String first, String second) {
                        String phone = second;
                        return 1;
                    }
                    private static void ignored(String first, String second, boolean copy) {
                        if (!copy) { return; }
                        String password = second;
                    }
                }
                """;
        List<SourceFile> files = RuleTests.project(Map.of("Profile.java", source));
        ScanContext context = new ScanContext(temp, files, List.of(), List.of());
        assertThat(SensitiveArgumentsPrecisionTest.inspect(context)).hasSize(2)
                .allSatisfy(item -> assertThat(item.reportMessage()).doesNotContain("CloudCarpet", "926000"))
                .extracting(Violation::ruleCode).containsExactlyInAnyOrder("jr:19", "jr:1283");
    }
}
