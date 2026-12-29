package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.flow.FlowState;
import ru.akvine.zond.rules.flow.FlowValue;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class StreamInputsPrecisionTest {
    private final AlwaysNullDereferenceRule rule = new AlwaysNullDereferenceRule();

    @ParameterizedTest
    @ValueSource(strings = {"Objects::isNull", "x -> x == null", "x -> Objects.isNull(x)", "x -> !(x != null)"})
    public void suppressesOnlyProvenEmptySelections(String predicate) {
        String source = """
                import java.util.*;
                import java.util.stream.Stream;
                class Handler {
                    public void run(String s) {
                        List<String> rows = List.of("value");
                        List<String> copy = rows;
                        List<String> fixed = Arrays.asList("x", "y");
                        List<String> changed = Arrays.asList("x", "y");
                        List<String> input = Arrays.asList("x", s);
                        rows.stream().filter(%1$s).forEach(t -> t.length());
                        copy.stream().filter(%1$s).forEach(t -> t.length());
                        fixed.stream().filter(%1$s).forEach(t -> t.length());
                        input.stream().filter(%1$s).forEach(t -> t.length());
                        input.stream().filter(Objects::nonNull).filter(%1$s).forEach(t -> t.length());
                        changed.set(0, s);
                        changed.stream().filter(%1$s).forEach(t -> t.length());
                        Stream.ofNullable(s).filter(%1$s).forEach(t -> t.length());
                        Stream.of(s, "x").filter(%1$s).forEach(t -> t.length());
                        Stream.of("x", "y").filter(%1$s).forEach(t -> t.length());
                        Stream.<String>empty().filter(%1$s).forEach(t -> t.length());
                        Collections.singletonList("x").stream().filter(%1$s).forEach(t -> t.length());
                        Collections.singletonList(s).stream().filter(%1$s).forEach(t -> t.length());
                        Arrays.asList("x", "y").stream().filter(%1$s).forEach(t -> t.length());
                        Arrays.asList("x", s).stream().filter(%1$s).forEach(t -> t.length());
                        List.copyOf(rows).stream().filter(%1$s).forEach(t -> t.length());
                    }
                }
                """.formatted(predicate);
        assertThat(RuleTests.lines(rule, source)).as(source).containsExactly(13, 16, 18, 22, 24);
    }

    @Test
    public void verifiesThatTheJdkActuallyInvokesTheFailingLambda() {
        String absent = null;
        assertThatCode(() -> Stream.ofNullable(absent).filter(Objects::isNull).forEach(s -> s.length()))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> Stream.of(absent, "x").filter(Objects::isNull).forEach(s -> s.length()))
                .isInstanceOf(NullPointerException.class);
        List<String> values = Arrays.asList("x", "y");
        assertThatCode(() -> values.stream().filter(Objects::isNull).forEach(s -> s.length())).doesNotThrowAnyException();
        values.set(0, absent);
        assertThatThrownBy(() -> values.stream().filter(Objects::isNull).forEach(s -> s.length()))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    public void immutableFieldFactsSurviveCallsButNotReceiverReassignment() {
        FlowState state = new FlowState();
        state.assign("row", FlowValue.unknown());
        FlowValue missing = FlowValue.nullValue("checked", null);
        state.learnFinalRead("row.value()", missing, "row");
        state.forgetFactsOf("row");
        assertThat(state.fact("row.value()")).isEqualTo(missing);
        state.assign("row", FlowValue.unknown());
        assertThat(state.fact("row.value()")).isNull();
    }
}
