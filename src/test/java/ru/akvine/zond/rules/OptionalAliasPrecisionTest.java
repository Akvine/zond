package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.OptionalRuntimePrecisionTest.Route;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalAliasPrecisionTest {
    public static Route read(String members, String body) {
        return new Route(members + " private static Object use() { " + body + " }", "use()", "");
    }

    @Test
    public void preservesOnlyGuardsForTheValueReadAtRuntime(@TempDir Path temp) throws Exception {
        String list = "List<TYPE> entries = new ArrayList<>(List.of(FILLED)); ";
        String both = "List<TYPE> entries = List.of(FILLED, OPTION); int index = 0; ";
        String array = "TYPE[] entries = new Optional[]{FILLED}; ";
        String check = "if (entries.get(0).isEmpty()) { return null; } ";
        String read = " return entries.get(0).get();";
        String guard = "if (entries.stream().anyMatch(Optional::isEmpty)) { return null; } ";
        String box = "public static class Box { public TYPE item = FILLED; public void update() { item = OPTION; } }";
        String instance = "Box box = new Box(); Box copy = box; if (!box.item.isPresent()) { return null; } ";
        String base = "public static class Base { public TYPE fetch() { return FILLED; } } ";
        String implementation = " { public TYPE fetch() { return OPTION; } } ";
        OptionalRuntimePrecisionTest.verify(temp, List.of(
                read("private static TYPE value = FILLED; private static void set(TYPE next) { value = next; }",
                        "if (value.isEmpty()) { return null; } set(OPTION); return value.get();"),
                read("private static volatile TYPE value = FILLED;",
                        "if (!value.isPresent()) { return null; } value = OPTION; return value.get();"),
                read(box, instance + "copy.item = OPTION; return box.item.get();"),
                read(box, instance + "copy.update(); return box.item.get();"),
                read("private static TYPE pending = FILLED; private static TYPE next() {"
                                + " TYPE result = pending; pending = OPTION; return result; }",
                        "if (next().isPresent()) { return next().get(); } return null;"),
                read("", array + "TYPE[] copy = entries; if (!entries[0].isPresent()) { return null; }"
                        + " copy[0] = OPTION; return entries[0].get();"),
                read("", list + check + "entries.set(0, OPTION);" + read),
                read("", list + "List<TYPE> copy = entries; " + guard + "copy.set(0, OPTION);" + read),
                read("", list + guard + "Collections.fill(entries, OPTION);" + read),
                read("", "Map<String,TYPE> m = new HashMap<>(); m.put(\"x\", FILLED); Map<String,TYPE> alias = m;"
                        + " if (m.get(\"x\").isEmpty()) { return null; } alias.put(\"x\", OPTION); return m.get(\"x\").get();"),
                read("", both + "if (entries.get(index++).isPresent()) { return entries.get(index++).get(); } return null;"),
                read("", both + "if (entries.get(index).isEmpty()) { return null; } index = 1; return entries.get(index).get();"),
                read(base + "public static final class Impl extends Base" + implementation,
                        "Base base = new Impl(); return base.fetch().get();"),
                read("public interface Source { TYPE fetch(); } public static final class Impl implements Source" + implementation,
                        "Source value = new Impl(); return value.fetch().get();"),
                read("private static String fetch(TYPE value) { return value.get(); }",
                        "try { return fetch(EMPTY); } catch (NoSuchElementException missing) {"
                                + " if (ENABLED) { return null; } throw missing; }"),
                read("private static Supplier<String> later(TYPE input) { return () -> input.get(); }",
                        "Supplier<String> delayed; try { delayed = later(OPTION); }"
                                + " catch (NoSuchElementException missing) { return null; } return delayed.get();")));
    }

    @Test
    public void checksBothNumericAndDatePathsThroughTheSameParser(@TempDir Path temp) throws Exception {
        String parse = """
                private static final DateTimeFormatter PATTERN = DateTimeFormatter
                        .ofPattern("dd MMM uuuu HH:mm", Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
                private static Optional<Duration> period(String value, Clock reference) {
                    if (value == null || value.isBlank()) { return Optional.empty(); }
                    String raw = value.trim();
                    try {
                        if (raw.chars().allMatch(c -> c >= '0' && c <= '9')) {
                            return Optional.of(Duration.ofSeconds(Long.parseLong(raw)));
                        }
                        LocalDateTime end = LocalDateTime.parse(raw, PATTERN);
                        Duration delay = Duration.between(reference.instant(), end.toInstant(ZoneOffset.UTC));
                        return Optional.of(delay.isNegative() ? Duration.ZERO : delay);
                    } catch (DateTimeParseException | NumberFormatException bad) {
                        return Optional.empty();
                    }
                }
                """;
        String clock = "Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)";
        OptionalRuntimePrecisionTest.verify(temp, List.of(
                new Route(parse, "period(ENABLED ? \" 003 \" : \"9999999999999999999999\", " + clock + ")"),
                new Route(parse, "period(ENABLED ? \"29 Feb 2024 10:30\" : \"29 Feb 2023 10:30\", " + clock + ")")));
        String dynamic = "import java.util.*; import java.time.*; import java.time.format.*; class Parser { " + parse
                + " public void run(String value, Clock clock) { period(value, " + clock + ").get();"
                + " period(\"29 Feb 2024 10:30\", clock).get(); } }";
        assertThat(RuleTests.check(new OptionalMisuseRule(), dynamic)).hasSize(2);
    }

    @Test
    public void doesNotTrustUnknownReceiversOrAnotherInvocationOfAGetter() {
        String code = """
                import java.util.*;
                abstract class Reader {
                    public abstract Optional<String> offer();
                    public void use(Reader service, List<Optional<String>> items, int i) {
                        if (service.offer().isPresent()) { service.offer().get(); }
                        if (items.get(i).isPresent()) { items.get(i).get(); }
                        if (items.get(i).isPresent()) { change(items); items.get(i).get(); }
                    }
                    public void change(List<Optional<String>> values) {}
                }
                """;
        assertThat(RuleTests.lines(new OptionalMisuseRule(), code)).containsExactly(5, 7);
    }
}
