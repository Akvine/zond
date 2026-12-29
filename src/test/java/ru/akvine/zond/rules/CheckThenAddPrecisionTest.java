package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.ContainsBeforeAddRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

public class CheckThenAddPrecisionTest {
    private final ContainsBeforeAddRule duplicates = new ContainsBeforeAddRule();
    private final ListContainsInLoopRule linear = new ListContainsInLoopRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "if (!seen.contains(item)) { seen.add(item); }",
            "if (seen.contains(item)) { continue; } seen.add(item);",
            "if (seen.contains(item)) { note(true); } else { seen.add(item); }",
            "if (!seen.contains(item) && valid) { seen.add(item); }",
            "if (seen.contains(item) || !valid) { continue; } seen.add(item);",
            "List<String> same = seen; String alias = item; if (!same.contains(alias)) { seen.add(item); }",
            "boolean found = seen.contains(item); if (!found) { seen.add(item); }",
            "boolean absent = !seen.contains(item); if (absent) { seen.add(item); }",
            "note(!seen.contains(item) && seen.add(item));",
            "note(seen.contains(item) ? false : seen.add(item));"
    })
    public void aGuardedAdditionReceivesOneSpecificFinding(String statement) {
        String source = method(statement);
        assertThat(RuleTests.lines(duplicates, source)).containsExactly(7);
        assertThat(RuleTests.check(linear, source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "note(seen.contains(item)); seen.add(item);",
            "if (seen.contains(item)) { seen.add(item); }",
            "if (!seen.contains(item) || valid) { seen.add(item); }",
            "if (!seen.contains(item)) { item = item.trim(); seen.add(item); }",
            "if (!seen.contains(item)) { List<String> same = seen; same.clear(); seen.add(item); }",
            "boolean absent = !seen.contains(item); if (!absent) { seen.add(item); }",
            "note(seen.contains(item) && seen.add(item));",
            "if (!seen.contains(item)) { Runnable later = () -> seen.add(item); }"
    })
    public void unrelatedWritesDoNotHideARealLinearLookup(String statement) {
        String source = method(statement);
        assertThat(RuleTests.check(duplicates, source)).isEmpty();
        assertThat(RuleTests.lines(linear, source)).containsExactly(7);
    }

    @Test
    public void rejectsReassignmentsNewListsInsideALoopAndCallsWithDifferentEffects() {
        String code = """
                import java.util.*;
                class Keys {
                    public void collect(List<String> names, List<String> seen, Queue<String> work) {
                        for (String value : names) {
                            if (!seen.contains(value)) { seen = new ArrayList<>(); seen.add(value); }
                            List<String> local = new ArrayList<>();
                            if (!local.contains(value)) { local.add(value); }
                            if (!seen.contains(work.poll())) { seen.add(work.poll()); }
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(duplicates, code)).isEmpty();
    }

    @Test
    public void doesNotQuoteLiteralContentsInTheExplanation() {
        String code = method("if (!seen.contains(\"unit-marker-123\")) { seen.add(\"unit-marker-123\"); }");
        assertThat(RuleTests.check(duplicates, code)).extracting(Violation::message).singleElement()
                .asString().doesNotContain("unit-marker-123");
    }

    public String method(String statement) {
        return """
                import java.util.*;
                class Names {
                    public void note(boolean found) {}
                    public void collect(List<String> names, List<String> seen, boolean valid) {
                        for (String next : names) {
                            String item = next;
                            %s
                        }
                    }
                }
                """.formatted(statement);
    }
}
