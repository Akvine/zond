package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.ComparatorContractRule;
import ru.akvine.zond.rules.logical.RegexMetacharacterLiteralRule;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class JavaFunctionContractPrecisionTest {
    @Test
    public void javaPatternFlagsAffectTheSyntaxOfTheSameValue() {
        assertThatThrownBy(() -> Pattern.compile("(unclosed", Pattern.CASE_INSENSITIVE))
                .isInstanceOf(PatternSyntaxException.class);
        assertThat(Pattern.compile("(unclosed", Pattern.CASE_INSENSITIVE | Pattern.LITERAL)
                .matcher("(UNCLOSED").matches()).isTrue();
        String source = """
                import java.util.regex.Pattern;
                import static java.util.regex.Pattern.DOTALL;
                class Format {
                    private static final int OPTIONS = Pattern.MULTILINE | Pattern.CASE_INSENSITIVE;
                    public void run(int flags) {
                        Pattern.compile("(unclosed", Pattern.CASE_INSENSITIVE);
                        Pattern.compile("[", Pattern.MULTILINE | Pattern.DOTALL);
                        Pattern.compile("[", DOTALL);
                        Pattern.compile("[", OPTIONS);
                        Pattern.compile("[", 0);
                        Pattern.compile("(", Pattern.LITERAL);
                        Pattern.compile("(", Pattern.LITERAL | Pattern.CASE_INSENSITIVE);
                        Pattern.compile("(", flags);
                        Pattern.compile("ok", -1);
                        Pattern.compile("ok", Pattern.DOTALL);
                        Pattern.compile("ok # [", Pattern.COMMENTS);
                    }
                }
                """;
        assertThat(RuleTests.lines(new RegexMetacharacterLiteralRule(), source))
                .containsExactly(6, 7, 8, 9, 10, 14);
    }

    @Test
    public void localFlagAndPatternNamesDoNotImplyJdkConstants() {
        String code = """
                import java.util.regex.Pattern;
                class Parser {
                    public void parse(int DOTALL) {
                        Pattern.compile("(", DOTALL);
                        Pattern.compile("(", custom.Flags.LITERAL);
                    }
                }
                """;
        assertThat(RuleTests.lines(new RegexMetacharacterLiteralRule(), code)).isEmpty();
    }

    @Test
    public void comparatorContractFollowsLambdaTargetIncludingReturnCastAndAssignment() {
        String code = """
                import java.util.Comparator;
                class Ordering {
                    public Comparator<User> direct() {
                        return (a, b) -> a.rank() < b.rank() ? -1 : 1;
                    }
                    public java.util.Comparator<User> block() {
                        return (a, b) -> { if (a.before(b)) { return -1; } return 1; };
                    }
                    public void init() {
                        Comparator<User> order;
                        order = (x, y) -> x.before(y) ? -1 : 1;
                        Object cast = (Comparator<User>) (x, y) -> x.before(y) ? -1 : 1;
                    }
                    public Comparator<User> valid() {
                        return (x, y) -> x.equals(y) ? 0 : x.before(y) ? -1 : 1;
                    }
                    public IntBinaryOperator difference() {
                        return (x, y) -> x < y ? -1 : 1;
                    }
                }
                """;
        assertThat(RuleTests.lines(new ComparatorContractRule(), code)).containsExactly(4, 7, 11, 12);
    }

    @Test
    public void unrelatedFunctionsDoNotHaveToReturnZero() {
        String code = """
                import business.Comparator;
                class Decisions {
                    Comparator<Integer> pick = (a, b) -> a > b ? 1 : -1;
                    ComparatorFactory<Integer> choose = (a, b) -> a > b ? 1 : -1;
                    public Comparator<Integer> fallback() { return (x, y) -> x < y ? -1 : 1; }
                }
                """;
        assertThat(RuleTests.lines(new ComparatorContractRule(), code)).isEmpty();
    }
}
