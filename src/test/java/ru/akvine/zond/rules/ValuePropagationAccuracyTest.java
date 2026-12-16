package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.RedundantBooleanReturnRule;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.ConstantConditionRule;
import ru.akvine.zond.rules.logical.IdenticalBranchesRule;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;
import ru.akvine.zond.rules.logical.ShadowedFieldWriteRule;

public class ValuePropagationAccuracyTest {
    private final Rule constants = new ConstantConditionRule();
    private final Rule nulls = new AlwaysNullDereferenceRule();
    private final Rule writes = new ShadowedFieldWriteRule();
    private final Rule branches = new IdenticalBranchesRule();
    private final Rule conversions = new RedundantBooleanReturnRule();

    @Test
    public void locatesTheDereferenceThatPrecedesTheGuard() {
        List<Violation> findings = RuleTests.check(constants, """
                class Account {
                    int merge(Object value, Object other) {
                        if (value.equals(other)) {
                            return 1;
                        } else if (value == null || value.hashCode() == 0) {
                            return 2;
                        }
                        return 3;
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(3);
        assertThat(findings.getFirst().message()).contains("value.equals(other)", "строке 5", "NullPointerException");
    }

    @Test
    public void guardMustExecuteOnEveryPathToTheCall() {
        assertThat(RuleTests.lines(constants, """
                class Account {
                    int merge(Object value, Object other) {
                        if (value != null && other != null && value.equals(other)) {
                            return 1;
                        } else if (value == null || value.hashCode() == 0) {
                            return 2;
                        }
                        return 3;
                    }
                    boolean inspect(boolean enabled, Object value) {
                        if (enabled) {
                            value.hashCode();
                        }
                        return value == null;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void tracksTheSameReferenceThroughAliasesAndEarlyReturns() {
        List<Violation> findings = RuleTests.check(constants, """
                import java.util.Objects;
                class Session {
                    boolean expired(String id, boolean active) {
                        String observed = id;
                        if (!active) {
                            return true;
                        }
                        int length = observed.length();
                        if (Objects.isNull(id)) {
                            return false;
                        }
                        return length == 0;
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(9);
        assertThat(findings.getFirst().message()).contains("observed.length()", "Objects.isNull(id)");
    }

    @Test
    public void killsTheDereferenceWhenAnAliasIsReboundOnOnePath() {
        assertThat(RuleTests.lines(constants, """
                class Session {
                    boolean expired(String id, boolean changed, String next) {
                        String observed = id;
                        int length = observed.length();
                        if (changed) {
                            id = next;
                        }
                        if (id == null) {
                            return true;
                        }
                        return length == 0;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void equalLookingAccessesOnTwoPathsHaveNoSingleCause() {
        List<Violation> found = RuleTests.check(constants, """
                class Worker {
                    void run(boolean fast, String item) {
                        if (fast) {
                            item.trim();
                        } else {
                            item.trim();
                        }
                        if (item == null) {
                            return;
                        }
                    }
                }
                """);
        assertThat(found).extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void copyOfFlagRetainsNullOutcomeEvenAfterRewritingOriginalFlag() {
        assertThat(RuleTests.lines(nulls, """
                class Worker {
                    int run(String item) {
                        boolean missing = item == null;
                        boolean invalid = missing;
                        missing = false;
                        if (invalid) {
                            return item.length();
                        }
                        return 0;
                    }
                }
                """)).containsExactly(7);
    }

    @Test
    public void writesToTheValueOrTheCopyCancelCopiedEvidence() {
        assertThat(RuleTests.lines(nulls, """
                class Worker {
                    int run(String item, String next) {
                        boolean missing = item == null;
                        boolean invalid = missing;
                        item = next;
                        if (invalid) {
                            return item.length();
                        }
                        return 0;
                    }
                    int reset(String item, boolean next) {
                        boolean missing = item == null;
                        boolean invalid = missing;
                        invalid = next;
                        if (invalid) {
                            return item.length();
                        }
                        return 0;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void copyOfComparisonCarriesArrayBoundAndForgetsItAfterIndexUpdate() {
        assertThat(RuleTests.lines(new IndexOutOfBoundsRule(), """
                class Lookup {
                    int read(int[] values, int index) {
                        boolean outside = index >= values.length;
                        boolean retry = outside;
                        if (retry) {
                            return values[index];
                        }
                        return 0;
                    }
                    int reset(int[] values, int index, int next) {
                        boolean outside = index >= values.length;
                        boolean retry = outside;
                        index = next;
                        if (retry) {
                            return values[index];
                        }
                        return 0;
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    public void compoundAssignmentToParameterDoesNotUpdateTheWiderField() {
        assertThat(RuleTests.lines(writes, """
                class Reader {
                    long position;
                    int read(int position, int count) {
                        if (count != -1) {
                            position += count;
                        }
                        return count;
                    }
                    int fixed(int position, int count) {
                        if (count != -1) {
                            this.position += count;
                        }
                        return count;
                    }
                }
                """)).containsExactly(5);
    }

    @Test
    public void readsOnEitherBranchFinallyAndLoopBackEdgeKeepTheValueLive() {
        assertThat(RuleTests.lines(writes, """
                class Example {
                    int cursor;
                    int first(int cursor, boolean save) {
                        cursor++;
                        if (save) {
                            this.cursor = cursor;
                        }
                        return 0;
                    }
                    void second(int cursor) {
                        try {
                            cursor += 2;
                        } finally {
                            this.cursor = cursor;
                        }
                    }
                    void third(int cursor, boolean again) {
                        while (again) {
                            cursor++;
                        }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void distinguishesAnOverwrittenValueFromANewDefinition() {
        assertThat(RuleTests.lines(writes, """
                class Ledger {
                    int amount;
                    int update(int amount) {
                        amount += 1;
                        amount = 12;
                        return amount;
                    }
                    int reset(int amount) {
                        amount = 1;
                        return this.amount;
                    }
                }
                """)).containsExactly(4, 9);
    }

    @Test
    public void avoidsIntentionalRebindingsAndDifferentOwners() {
        assertThat(RuleTests.lines(writes, """
                class Ledger {
                    final int limit = 100;
                    int amount;
                    String label;
                    void a(int limit) { limit++; }
                    static void b(int amount) { amount++; }
                    int c(int amount) { return amount += 2; }
                    void d(String label) { label = null; }
                    void e(int label) { label += 1; }
                    void f(int amount) { if (false) { amount++; } }
                    class Nested {
                        void g(int amount) { amount++; }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void duplicatedComputationInAnElseIfIsReportedAtTheSecondWrite() {
        assertThat(RuleTests.lines(branches, """
                class Lookup {
                    int get(String kind, int[] array, int index) {
                        int number = index;
                        if (kind.startsWith("one")) {
                            number = array[index + 1]; // special selection
                        } else if (kind.startsWith("two")) {
                            number = array[index + 1];
                        }
                        return number;
                    }
                }
                """)).containsExactly(7);
    }

    @Test
    public void separateOperandsAndReusedSentinelsHaveDifferentMeaning() {
        assertThat(RuleTests.lines(branches, """
                class Lookup {
                    int get(String kind, int[] array, int index) {
                        if (kind.startsWith("one")) {
                            return array[index + 1];
                        } else if (kind.startsWith("two")) {
                            return array[index + 2];
                        } else if (kind.startsWith("three")) {
                            return 0;
                        } else if (kind.startsWith("four")) {
                            return 0;
                        }
                        return 3;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void foldsPureConversionsOnBothPolarities() {
        List<Violation> findings = RuleTests.check(conversions, """
                class Config {
                    String format(boolean flag) {
                        return flag ? Boolean.toString(true) : Boolean.toString(false);
                    }
                    String invert(boolean flag) {
                        return flag ? String.valueOf(false) : String.valueOf(true);
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(3, 6);
        assertThat(findings.getFirst().message()).contains("Boolean.toString(flag)");
        assertThat(findings.getLast().message()).contains("String.valueOf(!(flag))");
    }

    @Test
    public void avoidsProjectedConversionsThatChangeDispatchOrUnboxing() {
        assertThat(RuleTests.lines(conversions, """
                class Config {
                    String format(Boolean flag) {
                        return flag ? String.valueOf(true) : String.valueOf(false);
                    }
                    String convert(boolean flag) {
                        return flag ? String.valueOf(true) : Boolean.toString(false);
                    }
                    String other(boolean flag, Config Boolean) {
                        return flag ? Boolean.toString(true) : Boolean.toString(false);
                    }
                    String toString(boolean flag) {
                        return Boolean.toString(flag);
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void userDefinedClassWithTheSameNameIsNotAPureJdkOperation() {
        assertThat(RuleTests.lines(conversions, """
                class Boolean {
                    static String toString(boolean flag) { return "custom"; }
                }
                class Config {
                    String format(boolean flag) {
                        return flag ? Boolean.toString(true) : Boolean.toString(false);
                    }
                }
                """)).isEmpty();
    }
}
