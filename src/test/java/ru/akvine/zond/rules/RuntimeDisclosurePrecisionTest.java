package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Один и тот же синтетический исходник читают Zond и javac. Эталон определяет фактическое содержимое событий. */
public class RuntimeDisclosurePrecisionTest {
    private static final String SECRET = "unit-marker-alpha";
    private static final String CONTACT = "unit-marker-beta";
    private static final String HEADER = """
            import java.util.*;
            import org.slf4j.Logger;
            public class DisclosureProbe {
                public record View(String left, String right) {}
                public record ShortView(String name, String detail) {
                    public String toString() { return name; }
                }
                public static String first(String x, String y) { return x; }
                public static String second(String x, String y) { return y; }
                public static void run(Logger log, String password, String email, String status) {
            """;

    @TempDir
    public Path folder;

    public static List<String> programs() {
        List<String> programs = new ArrayList<>();
        for (String item : List.of("password", "email", "status")) {
            for (String expression : List.of(
                    "X", "X.trim()", "X.toUpperCase(Locale.ROOT)", "X.length()", "X.isEmpty()",
                    "Objects.toString(X)", "Objects.hash(X)", "Objects.requireNonNull(X)",
                    "String.valueOf(X)", "String.join(\",\", status, X)", "String.join(X, status, status)",
                    "String.format(\"%2$s\", status, X)", "String.format(\"%1$s\", status, X)",
                    "\"%s=%<s\".formatted(status, X)", "String.format(\"%b\", X)",
                    "new StringBuilder().append(status).append(X)", "new StringBuilder(X).length()",
                    "new StringJoiner(\",\").add(status).add(X)", "Arrays.toString(new Object[]{status, X})",
                    "List.of(status, X)", "List.of(status, X).get(0)", "List.of(status, X).get(1)",
                    "Map.of(\"a\", status, \"b\", X).get(\"a\")", "Map.of(\"a\", status, \"b\", X).get(\"b\")",
                    "Map.of(\"k\", X).keySet()", "Map.of(\"k\", X).values()",
                    "first(status, X)", "second(status, X)", "first(second(status, X), status)",
                    "new View(status, X)", "new View(status, X).left()", "new View(status, X).right()",
                    "new ShortView(status, X)", "new ShortView(X, status)",
                    "Optional.of(X).get()", "Optional.of(X).orElse(status)", "Optional.of(status).orElse(X)",
                    "new String(X.toCharArray())", "X.replace(\" \", \"_\")",
                    "X.replaceAll(\".\", \"*\")", "X.replaceAll(\"^prefix-\", \"\")")) {
                programs.add("log.info(\"{}\", " + expression.replace("X", item) + ");");
            }
            for (String statement : List.of(
                    "log.info(\"done\", X);", "log.info(\"{}\", status, X);", "log.info(\"{} {}\", status, X);",
                    "log.atInfo().addArgument(X).log(\"done\");", "log.atInfo().addArgument(X).log(\"{}\");",
                    "log.atInfo().addKeyValue(\"entry\", X).log(\"done\");",
                    "StringBuilder b = new StringBuilder(); b.append(X); log.info(b.toString());",
                    "StringBuilder b = new StringBuilder(X); b.setLength(0); b.append(status); log.info(b.toString());",
                    "List<String> a = new ArrayList<>(); a.add(X); a.set(0, status); log.info(\"{}\", a);",
                    "List<String> a = new ArrayList<>(); a.add(X); log.info(\"{}\", a.get(0));",
                    "Map<String, String> m = new HashMap<>(); m.put(\"a\", X); m.remove(\"a\"); log.info(\"{}\", m);",
                    "Map<String, String> m = new HashMap<>(); m.put(\"a\", X); log.info(\"{}\", m.values());",
                    "String[] a = {status, X}; log.info(\"{}\", a[1]);",
                    "String[] a = {status, X}; a[1] = status; log.info(\"{}\", a[1]);",
                    "String[] a = {status, X}; log.info(\"{}\", (Object) a);")) {
                programs.add(statement.replace("X", item));
            }
        }
        return programs;
    }

    @Test
    public void actualEventsAndPredictionsAgreeForBothDataClasses() throws Exception {
        compareEvents(programs(), false);
    }

    @Test
    public void actualOutputUsesTheArgumentsAtTheTimeOfFormatting() throws Exception {
        List<String> statements = new ArrayList<>();
        for (String value : List.of("password", "email", "status")) {
            for (String log : List.of("log.info(\"{}\", args);", "log.atInfo().log(\"{}\", args);",
                    "log.info(String.format(\"%1$s\", args));", "log.info(\"%1$s\".formatted(args));")) {
                for (String setup : List.of(
                        "Object[] args = {status, status}; args[0] = X;",
                        "Object[] args = {X, X}; args[0] = status;",
                        "Object[] args = new Object[2]; args[1] = status; args[0] = X;",
                        "Object[] args = {status, status}; Object[] alias = args; alias[0] = X;",
                        "Object[] args = {status, X}; System.arraycopy(args, 1, args, 0, 1);",
                        "Object[] args = {X, X}; Arrays.fill(args, 0, 1, status);",
                        "Object[] args = {status, X}; args[0] = args[1];",
                        "Object[] args = {X, status};",
                        "Object[] args = {X, X}; Object ref = args; args[0] = status;")) {
                    statements.add(setup.replace("X", value) + " " + log);
                }
                statements.add("Object[] args = {" + value + ", status}; " + log + " args[0] = status;");
                statements.add("Object[] args = {status, status}; " + log + " args[0] = " + value + ";");
            }
        }
        compareEvents(statements, true);
    }

    @Test
    public void documentsWhyPostCallMutationsDependOnWhenAnAppenderFormatsTheEvent() throws Exception {
        String source = HEADER + """
                        Object[] args = {status, status};
                        log.info("{}", args);
                        args[0] = password;
                    }
                }
                """;
        RuntimeLogProbe.Invocation invoke = (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, String.class, String.class, String.class)
                        .invoke(null, logger, SECRET, CONTACT, "ok");
        assertThat(RuntimeLogProbe.execute(folder, source, invoke, true).getFirst().getFormattedMessage()).isEqualTo("ok");
        assertThat(RuntimeLogProbe.execute(folder, source, invoke, false).getFirst().getFormattedMessage()).isEqualTo(SECRET);
    }

    @Test
    public void wrapperUsesThePatternAndArrayOfThisInvocation() throws Exception {
        String helpers = """
                    public static void relay(Logger logger, String text, Object... parts) {
                        delegate(logger, text, parts);
                    }
                    public static void delegate(Logger logger, String text, Object[] parts) {
                        emit(logger, text, parts);
                    }
                    public static void emit(Logger logger, String pattern, Object... parameters) {
                        String message = pattern;
                        Object[] copy = parameters;
                        logger.info(message, copy);
                    }
                    public static void formatted(Logger logger, String pattern, String... values) {
                        logger.info(pattern.formatted((Object[]) values));
                    }
                    public static void indexed(Logger logger, Object... data) {
                        logger.info("{}", data[1]);
                    }
                    public static void fluent(Logger logger, String pattern, Object[] data) {
                        logger.atInfo().log(pattern, data);
                    }
                    public static void format(Logger logger, String pattern, Object... data) {
                        logger.info(String.format(Locale.ROOT, pattern, data));
                    }
                """;
        List<String> programs = new ArrayList<>();
        for (String value : List.of("password", "email", "status")) {
            for (String call : List.of(
                    "emit(log, \"{}\", X, status);", "emit(log, \"{}\", status, X);",
                    "emit(log, \"ok\", X);", "emit(log, \"{} {}\", status, X);",
                    "delegate(log, \"{}\", new Object[]{X, status});",
                    "delegate(log, \"{}\", new Object[]{status, X});",
                    "relay(log, \"{}\", X, status, status);", "relay(log, \"{}\", status, X, X);",
                    "Object[] a = {status, status}; a[0] = X; emit(log, \"{}\", a);",
                    "Object[] a = {X, X}; a[0] = status; relay(log, \"{}\", a);",
                    "Object[] a = {status, X}; relay(log, \"{}\", a.clone());",
                    "indexed(log, X, status);", "indexed(log, status, X);",
                    "fluent(log, \"{}\", new Object[]{X, status});",
                    "fluent(log, \"{}\", new Object[]{status, X});",
                    "formatted(log, \"%1$s\", status, X);", "formatted(log, \"%2$s\", status, X);",
                    "format(log, \"%1$s\", status, X);", "format(log, \"%2$s\", status, X);")) {
                programs.add(call.replace("X", value));
            }
        }
        compareEvents(programs, true, helpers);
    }

    public void compareEvents(List<String> programs, boolean immediate) throws Exception {
        compareEvents(programs, immediate, "");
    }

    public void compareEvents(List<String> programs, boolean immediate, String helpers) throws Exception {
        String source = HEADER + programs.stream().map(program -> "            { " + program + " }\n")
                .collect(Collectors.joining()) + "    }\n" + helpers + "}\n";
        List<String> events = RuntimeLogProbe.execute(folder, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, String.class, String.class, String.class)
                        .invoke(null, logger, SECRET, CONTACT, "ok"), immediate)
                .stream().map(event -> event.getFormattedMessage() + " " + event.getKeyValuePairs()).toList();
        assertThat(events).hasSameSizeAs(programs);
        List<SourceFile> files = RuleTests.project(java.util.Map.of("DisclosureProbe.java", source));
        Set<Integer> secrets = lines(new SensitiveDataLoggingRule(), files);
        Set<Integer> contacts = lines(new PersonalDataLoggingRule(), files);
        List<String> mismatches = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            int line = (int) HEADER.lines().count() + i + 1;
            String observed = events.get(i).toLowerCase(Locale.ROOT);
            if (observed.contains(SECRET) != secrets.contains(line) || observed.contains(CONTACT) != contacts.contains(line)) {
                mismatches.add((observed.contains(SECRET) || observed.contains(CONTACT) ? "miss " : "extra ")
                        + programs.get(i));
            }
        }
        assertThat(mismatches).isEmpty();
    }

    public static Set<Integer> lines(ProjectRule rule, List<SourceFile> files) {
        return rule.checkProject(files).stream().map(Violation::line).collect(Collectors.toSet());
    }

    @Test
    public void arrayCopiesUseTheSourceAtCopyTimeAndTheDestinationAtLogTime() throws Exception {
        List<String> programs = new ArrayList<>();
        for (String value : List.of("password", "email", "status")) {
            for (String log : List.of("log.info(\"{}\", args);", "log.atInfo().log(\"{}\", args);",
                    "log.info(String.format(\"%1$s\", args));", "log.info(\"%1$s\".formatted(args));")) {
                for (String preparation : List.of(
                        "Object[] a = {X, status}; Object[] args = a.clone(); a[0] = status;",
                        "Object[] a = {status, X}; Object[] args = Arrays.copyOf(a, a.length); a[0] = X;",
                        "Object[] a = {status, X, status}; Object[] args = Arrays.copyOfRange(a, 1, 3);",
                        "Object[] a = {X, status}; Object[] args = {status, X}; System.arraycopy(a, 0, args, 0, 2);",
                        "Object[] args = {status, X}; Collections.reverse(Arrays.asList(args));",
                        "Object[] args = {X, status}; Collections.reverse(Arrays.asList(args));",
                        "Object[] args = {status, X}; for (int i = 0; i < args.length; i++) { args[i] = X; }",
                        "Object[] args = {X, status}; for (int i = 0; i < args.length; i++) { args[i] = status; }",
                        "Object[] args = {X}; args = new Object[] {status, X};",
                        "Object[] args = {status, X}; Object[] a = args; Object[] b = a; b[0] = X;",
                        "List<String> initial = List.of(X, status); Object[] args = initial.toArray();",
                        "List<String> initial = List.of(status, X); Object[] args = initial.toArray(String[]::new);",
                        "Object[] args = Arrays.asList(X, status).toArray(new String[0]);",
                        "Object[] args = {status, X}; final boolean show = true; if (show) { args[0] = X; }",
                        "Object[] args = {status, X}; final boolean show = false; if (show) { args[0] = X; }")) {
                    programs.add(preparation.replace("X", value) + " " + log);
                }
            }
        }
        compareEvents(programs, true);
    }

    @Test
    public void changesInsideWrapperAndReadsFromCopiesFollowTheActualArgumentOrder() throws Exception {
        String helpers = """
                    public static void reorder(Logger logger, Object... parts) {
                        Collections.reverse(Arrays.asList(parts));
                        logger.info("{}", parts);
                    }
                    public static void switchValues(Logger logger, boolean useSecond, Object... parts) {
                        if (useSecond) { parts[0] = parts[1]; }
                        logger.info("{}", parts);
                    }
                    public static void snapshot(Logger logger, Object... parts) {
                        Object[] copy = parts.clone();
                        parts[0] = parts[1];
                        logger.info("{}", copy[0]);
                    }
                    public static void offset(Logger logger, Object... parts) {
                        Object[] copy = Arrays.copyOfRange(parts, 1, parts.length);
                        logger.info("{}", copy[0]);
                    }
                    public static void convert(Logger logger, Object... parts) {
                        parts[0] = parts[1].toString().trim();
                        logger.info("{}", parts[0]);
                    }
                    public static void rearrange(Logger logger, Object... parts) {
                        parts = new Object[]{parts[1], parts[0]};
                        logger.info("{}", parts);
                    }
                    public static void copy(Logger logger, Object... parts) {
                        reorder(logger, parts.clone());
                    }
                    public static void replace(Logger logger, boolean hide, Object... parts) {
                        parts[0] = hide ? "***" : parts[0];
                        logger.info("{}", parts);
                    }
                """;
        List<String> programs = new ArrayList<>();
        for (String value : List.of("password", "email", "status")) {
            for (String method : List.of("reorder", "switchValues", "snapshot", "offset", "convert", "rearrange",
                    "copy", "replace")) {
                List<String> flags = method.equals("switchValues") || method.equals("replace")
                        ? List.of("true, ", "false, ") : List.of("");
                for (String flag : flags) {
                    programs.add(method + "(log, " + flag + value + ", status);");
                    programs.add(method + "(log, " + flag + "status, " + value + ");");
                }
            }
        }
        compareEvents(programs, true, helpers);
    }
}
