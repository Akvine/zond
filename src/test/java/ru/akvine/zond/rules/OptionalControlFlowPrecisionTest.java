package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.EmptyOptionalAccessRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalControlFlowPrecisionTest {
    private static final String SOURCE = """
            import java.util.*;
            import java.util.stream.*;
            class Reader {
                public void run(boolean filled) {
                    %s
                }
            }
            """;

    public List<Integer> lines(String body) {
        return RuleTests.lines(new OptionalMisuseRule(), SOURCE.formatted(body));
    }

    @ParameterizedTest
    @CsvSource({"Optional<Integer>, Optional, get", "OptionalInt, OptionalInt, getAsInt",
            "OptionalLong, OptionalLong, getAsLong", "OptionalDouble, OptionalDouble, getAsDouble"})
    public void guardsAndCopiesReferToTheVersionThatIsActuallyRead(String type, String factory, String method) {
        String body = """
                TYPE value = filled ? FACTORY.of(1) : FACTORY.empty();
                TYPE saved = value;
                if (saved.isPresent()) { value.READ(); }
                if (!value.isPresent()) { value.READ(); }
                if (value.isEmpty()) { return; }
                value.READ();
                value = FACTORY.empty();
                if (saved.isPresent()) { value.READ(); }
                value = FACTORY.of(2);
                value.READ();
                """.replace("TYPE", type).replace("FACTORY", factory).replace("READ", method);
        assertThat(lines(body)).containsExactly(8, 12);
    }

    @ParameterizedTest
    @CsvSource({"Optional<Integer>, Optional, get", "OptionalInt, OptionalInt, getAsInt",
            "OptionalLong, OptionalLong, getAsLong", "OptionalDouble, OptionalDouble, getAsDouble"})
    public void aCatchMustHandleTheCorrectExceptionAtTheTimeOfExecution(String type, String factory, String method) {
        String body = """
                TYPE value = filled ? FACTORY.of(1) : FACTORY.empty();
                try { value.READ(); } catch (IllegalStateException ex) { }
                try { value.READ(); } catch (IllegalArgumentException | NoSuchElementException ex) { }
                try { value.READ(); } catch (NullPointerException | IllegalArgumentException ex) { }
                try { value.READ(); } catch (RuntimeException ex) { }
                try { value.READ(); } catch (NoSuchElementException ex) { throw ex; }
                value.ifPresent(n -> { value.READ(); });
                value.ifPresentOrElse(n -> {}, () -> { value.READ(); });
                try { List.of(1).forEach(n -> { value.READ(); }); } catch (NoSuchElementException ex) { }
                Runnable task;
                try { task = () -> { value.READ(); }; } catch (NoSuchElementException ex) { return; }
                task.run();
                """.replace("TYPE", type).replace("FACTORY", factory).replace("READ", method);
        assertThat(lines(body)).containsExactly(6, 8, 10, 12, 15);
    }

    @Test
    public void aLazyPipelineCanEscapeTheTryBlock() {
        String code = """
                Optional<Integer> value = filled ? Optional.of(1) : Optional.empty();
                Stream<Integer> later;
                try {
                    List<Integer> now = Stream.of(1).map(n -> value.get()).toList();
                    later = Stream.of(1).map(n -> value.get());
                } catch (NoSuchElementException expected) { return; }
                later.toList();
                """;
        assertThat(lines(code)).containsExactly(9);
    }

    @Test
    public void provenEmptyIsHandledOnlyWhenTheCatchCoversItsException() {
        String body = SOURCE.formatted("""
                Optional<String> value = Optional.empty();
                try { value.get(); } catch (NoSuchElementException expected) { }
                try { value.get(); } catch (IllegalStateException unrelated) { }
                """);
        assertThat(RuleTests.checkProject(new EmptyOptionalAccessRule(), Map.of("Reader.java", body)))
                .extracting(finding -> finding.line()).containsExactly(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Int", "Long", "Double"})
    public void unrelatedGettersWithTheSameNameAreIgnored(String suffix) {
        String source = """
                class Price {
                    public Price max() { return this; }
                    public int getAsTYPE() { return 1; }
                    public void use() { max().getAsTYPE(); }
                }
                """.replace("TYPE", suffix);
        assertThat(RuleTests.lines(new OptionalMisuseRule(), source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"value.or(() -> ready)", "value.or(() -> Optional.of(\"safe\"))",
            "ready.or(() -> value)", "value.or(() -> ready).map(String::strip)", "ready.map(String::length)",
            "ready.map(s -> s.trim())", "ready.filter(Objects::nonNull)", "ready.filter(s -> s != null)",
            "ready.flatMap(Optional::ofNullable)", "ready.flatMap(s -> Optional.ofNullable(s))",
            "Optional.of(ready).orElseThrow()", "Stream.of(1).findFirst()"})
    public void transformationsPreservingAnElementWorkForDirectAndSavedResults(String expression) {
        String body = """
                Optional<String> value = filled ? Optional.of("x") : Optional.empty();
                Optional<String> ready = Optional.of("ready");
                Optional<?> saved = %s;
                saved.get();
                %s.get();
                """.formatted(expression, expression);
        assertThat(lines(body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"value.or(() -> Optional.empty())", "ready.filter(Objects::isNull)",
            "ready.map(s -> filled ? s : null)", "value.map(String::strip)", "value.flatMap(Optional::of)",
            "ready.flatMap(s -> Optional.empty())", "Optional.of(value).orElseThrow()"})
    public void aNullableMapperOrAnEmptyFallbackCanRemoveAnElement(String expression) {
        String body = """
                Optional<String> value = filled ? Optional.of("x") : Optional.empty();
                Optional<String> ready = Optional.of("ready");
                Optional<?> saved = %s;
                saved.get();
                """.formatted(expression);
        assertThat(lines(body)).containsExactly(8);
    }

    @Test
    public void nullGuardMustCoverTheCurrentInputBeforeOfNullable() {
        String code = """
                String raw = filled ? "ready" : null;
                if (raw == null) { return; }
                Optional.ofNullable(raw).get();
                raw = null;
                Optional.ofNullable(raw).get();
                """;
        assertThat(lines(code)).containsExactly(9);
    }
}
