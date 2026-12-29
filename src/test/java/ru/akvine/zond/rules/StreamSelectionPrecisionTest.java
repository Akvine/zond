package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamSelectionPrecisionTest {
    private final AlwaysNullDereferenceRule certain = new AlwaysNullDereferenceRule();
    private final PossibleNullDereferenceRule possible = new PossibleNullDereferenceRule();

    public record Subject(String type, String model, String property) {
        public String value(String parameter) {
            return parameter + property;
        }

        public String predicate(boolean present, boolean objects) {
            if (!objects) {
                return "x -> " + value("x") + (present ? " != null" : " == null");
            }
            String name = present ? "nonNull" : "isNull";
            return property.isEmpty() ? "Objects::" + name : "x -> Objects." + name + "(" + value("x") + ")";
        }

        public String filter(boolean present, boolean objects, String terminal) {
            return "rows.stream().filter(" + predicate(present, objects) + ")" + terminal;
        }

        public String group(boolean present, boolean objects, String key, String steps) {
            return "Map<Boolean,List<" + type + ">> groups = rows.stream().collect(Collectors.partitioningBy("
                    + predicate(present, objects) + "));\ngroups.get(" + key + ")" + steps + ".forEach(t -> "
                    + value("t") + ".length());";
        }

        public String source(String body) {
            return """
                    import java.util.*;
                    import java.util.stream.Collectors;
                    class Handler {
                        %s
                        public void run(List<%s> rows) {
                            %s
                        }
                    }
                    """.formatted(model, type, body);
        }
    }

    public static Stream<Subject> subjects() {
        return Stream.of(new Subject("String", "", ""),
                new Subject("Row", "public static final class Row { public final String text;"
                        + " public Row(String v) { text = v; } }", ".text"),
                new Subject("Row", "public static final class Row { private final String text;"
                        + " public Row(String v) { this.text = v; } public String getText() { return this.text; } }", ".getText()"),
                new Subject("Row", "public record Row(String text) {}", ".text()"));
    }

    @ParameterizedTest
    @MethodSource("subjects")
    public void preservesSelectionOnlyForTheFilteredValue(Subject subject) {
        String item = subject.value("t");
        List<String> operations = List.of(".forEach(t -> " + item + ".length());",
                ".forEachOrdered(t -> { int size = " + item + ".length(); });",
                ".limit(2).sequential().forEach(t -> " + item + ".length());",
                ".map(t -> " + item + ".length()).toList();",
                ".anyMatch(t -> " + item + ".isEmpty());",
                ".filter(t -> " + item + ".isEmpty()).toList();");
        for (int i = 0; i < operations.size(); i++) {
            String terminal = operations.get(i);
            check(subject.source(subject.filter(true, i % 2 == 0, terminal)),
                    subject.source(subject.filter(false, i % 2 == 0, terminal)));
        }
    }

    @ParameterizedTest
    @MethodSource("subjects")
    public void respectsBothKeysAndTheDirectionOfThePartition(Subject subject) {
        for (boolean positive : List.of(true, false)) {
            String good = Boolean.toString(positive);
            String bad = Boolean.toString(!positive);
            check(subject.source(subject.group(positive, true, good, "")),
                    subject.source(subject.group(positive, true, bad, "")));
            check(subject.source(subject.group(positive, false, good, ".stream().skip(0)")),
                    subject.source(subject.group(positive, false, bad, ".stream().skip(0)")));
            check(subject.source(subject.group(positive, true, "Boolean." + good.toUpperCase(java.util.Locale.ROOT), ".stream()")),
                    subject.source(subject.group(positive, true, "Boolean." + bad.toUpperCase(java.util.Locale.ROOT), ".stream()")));
        }
    }

    public void check(String correct, String risk) {
        assertThat(RuleTests.lines(certain, correct)).as(correct).isEmpty();
        assertThat(RuleTests.lines(possible, correct)).as(correct).isEmpty();
        assertThat(RuleTests.check(certain, risk)).as(risk).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("условию отбора"));
    }

    @Test
    public void doesNotTransferAConditionToAnotherMemberOrAReplacement() {
        String source = """
                import java.util.*;
                import java.util.stream.Collectors;
                class Handler {
                    public record Row(String key, String name) {}
                    public void use(List<Row> rows, boolean all) {
                        rows.stream().filter(x -> x.key() == null).forEach(t -> t.name().length());
                        rows.stream().filter(x -> x.key() == null).map(x -> new Row("ok", "name"))
                                .forEach(t -> t.key().length());
                        rows.stream().filter(x -> x.key() == null || all).forEach(t -> t.key().length());
                        rows.stream().filter(x -> x.key() != null).filter(x -> x.key() == null).forEach(t -> t.key().length());
                        Map<Boolean,List<Row>> groups = rows.stream().collect(Collectors.partitioningBy(x -> x.key() == null));
                        groups.put(true, List.of(new Row("ok", "name")));
                        groups.get(true).forEach(t -> t.key().length());
                    }
                }
                """;
        assertThat(RuleTests.lines(certain, source)).isEmpty();
    }

    @Test
    public void rejectsMutableStateAndLookalikeApis() {
        String source = """
                import java.util.*;
                import java.util.function.*;
                class Rows {
                    public Rows filter(Predicate<String> test) { return this; }
                    public void forEach(Consumer<String> consumer) { consumer.accept("ok"); }
                }
                class Handler {
                    public static final class Row {
                        private volatile String text;
                        public String getText() { return text; }
                    }
                    public void use(List<Row> rows, Rows custom) {
                        custom.filter(Objects::isNull).forEach(t -> t.length());
                        rows.stream().filter(x -> x.getText() == null).peek(t -> t.text = "ok").forEach(t -> t.getText().length());
                    }
                }
                """;
        assertThat(RuleTests.lines(certain, source)).isEmpty();
    }
}
