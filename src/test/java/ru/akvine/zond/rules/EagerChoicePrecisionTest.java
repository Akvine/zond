package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.EagerNullFallbackRule;
import ru.akvine.zond.rules.performance.OptionalOrElseCallRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

public class EagerChoicePrecisionTest {
    private final OptionalOrElseCallRule optional = new OptionalOrElseCallRule();
    private final EagerNullFallbackRule nullable = new EagerNullFallbackRule();

    @Test
    public void verifiesThatTheJdkActuallyRunsTheEagerOperationsOnAHit() {
        AtomicInteger calls = new AtomicInteger();
        List<String> existing = List.of("hit");
        Supplier<List<String>> query = () -> {
            calls.incrementAndGet();
            return List.of("miss");
        };
        Optional<List<String>> selected = Optional.of(existing);
        assertThat(selected.orElse(query.get())).isSameAs(existing);
        assertThat(Objects.requireNonNullElse(existing, query.get())).isSameAs(existing);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(selected.orElseGet(query)).isSameAs(existing);
        assertThat(Objects.requireNonNullElseGet(existing, query)).isSameAs(existing);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(Objects.requireNonNullElseGet(null, query)).containsExactly("miss");
        assertThat(calls.get()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "selected.orElse(repository.findById(1));",
            "selected.orElse(copy(rows));",
            "selected.orElse(List.copyOf(rows));",
            "selected.orElse(rows.stream().filter(Objects::nonNull).toList());",
            "List<String> spare = query(repository); selected.orElse(spare);",
            "if (selected.isPresent()) { selected.orElse(repository.findById(1)); }",
            "if (other.isEmpty()) { selected.orElse(repository.findById(1)); }",
            "if (selected.filter(List::isEmpty).isEmpty()) { selected.orElse(query(repository)); }",
            "selected.orElse(other.isPresent() ? rows : query(repository));",
            "Objects.requireNonNullElse(rows, repository.findById(1));",
            "List<String> spare = query(repository); Objects.requireNonNullElse(rows, spare);",
            "requireNonNullElse(rows, new ArrayList<>(replacement));",
            "if (replacement == null) { requireNonNullElse(rows, query(repository)); }"
    })
    public void identifiesExpensiveWorkAndTheExactDecision(String body) {
        assertThat(issues(body)).singleElement().satisfies(issue -> {
            assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MAJOR);
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
            assertThat(issue.steps()).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Optional.<List<String>>empty().orElse(query(repository));",
            "Optional.ofNullable((List<String>) null).orElse(query(repository));",
            "Optional<List<String>> empty = Optional.empty(); empty.map(x -> x).orElse(query(repository));",
            "if (selected.isEmpty()) { selected.orElse(query(repository)); }",
            "if (selected.isPresent()) { return; } selected.orElse(query(repository));",
            "if (selected.isEmpty()) { selected.filter(List::isEmpty).orElse(query(repository)); }",
            "Optional<List<String>> original = selected; if (original.isEmpty()) { selected.orElse(query(repository)); }",
            "selected.orElse(selected.isPresent() ? rows : query(repository));",
            "selected.orElseGet(() -> query(repository));",
            "selected.orElseGet(() -> new ArrayList<>(rows));",
            "new Alternative().orElse(repository.findById(1));",
            "if (false) { selected.orElse(query(repository)); }",
            "List<String> spare = query(repository); print(spare); selected.orElse(spare);",
            "Objects.requireNonNullElse(null, repository.findById(1));",
            "List<String> empty = null; Objects.requireNonNullElse(empty, query(repository));",
            "if (Objects.isNull(rows)) { requireNonNullElse(rows, query(repository)); }",
            "Objects.requireNonNullElse(rows, rows == null ? query(repository) : rows);",
            "Objects.requireNonNullElseGet(rows, () -> query(repository));",
            "Objects.requireNonNullElse(rows, Collections.emptyList());",
            "Objects.requireNonNullElse(rows, new ArrayList<>(32));",
            "Objects.requireNonNullElse(rows, replacement);"
    })
    public void respectsMissingValuesGuardsOtherConsumersAndCustomTypes(String body) {
        assertThat(issues(body)).isEmpty();
    }

    @Test
    public void optionalPrimitiveAndNullDefaultUseTheirOwnLazyCounterparts() {
        String code = """
                import java.util.*;
                class Counter {
                    public long count(OptionalLong cached, List<Long> data) {
                        return cached.orElse(data.stream().mapToLong(Long::longValue).sum());
                    }
                }
                """;
        assertThat(RuleTests.check(optional, code)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("orElseGet", "обход потока"));
        assertThat(issues("requireNonNullElse(rows, query(repository));")).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("requireNonNullElseGet"));
    }

    @Test
    public void explainsTheSavedArgumentWithoutCopyingItsText() {
        optional.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(issues("List<String> backup = repository.findById(83742);\nselected.orElse(backup);"))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.message()).doesNotContain("83742", "backup");
                    assertThat(issue.steps()).extracting(Violation.Step::line)
                            .containsExactly(issue.line() - 1, issue.line());
                });
        assertThat(issues("selected.orElse(new ArrayList<>());")).singleElement().satisfies(issue -> {
            assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO);
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    public List<Violation> issues(String body) {
        String code = """
                import java.util.*;
                import static java.util.Objects.requireNonNullElse;
                @Repository interface ItemRepository { List<String> findById(int key); }
                class Alternative { public List<String> orElse(List<String> value) { return value; } }
                class Selection {
                    public List<String> query(ItemRepository repository) { return repository.findById(0); }
                    public List<String> copy(List<String> items) { return new LinkedList<>(items); }
                    public void use(Optional<List<String>> selected, Optional<List<String>> other, List<String> rows,
                                    List<String> replacement, ItemRepository repository) {
                        %s
                    }
                }
                """.formatted(body);
        List<Violation> issues = new ArrayList<>(RuleTests.check(optional, code));
        issues.addAll(RuleTests.check(nullable, code));
        return issues;
    }
}
