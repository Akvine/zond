package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NullArgumentRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ArgumentOrderPrecisionTest {
    @Test
    public void reportsDifferentBranchesAtOneCallInArgumentOrder() {
        String source = """
                class Render {
                    public int size(String first, boolean select, String last) {
                        if (select) {
                            return last.length();
                        }
                        return first.length();
                    }

                    public int run(boolean select) {
                        return size(null, select, null);
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new NullArgumentRule(), source);
        assertThat(findings).extracting(Violation::line).containsExactly(10, 10);
        assertThat(findings.getFirst().message()).contains("№1", "first");
        assertThat(findings.getLast().message()).contains("№3", "last");
    }
}
