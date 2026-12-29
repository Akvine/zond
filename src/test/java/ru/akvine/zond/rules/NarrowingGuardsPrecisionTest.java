package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.akvine.zond.rules.logical.NarrowingCastRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NarrowingGuardsPrecisionTest {
    private final NarrowingCastRule rule = new NarrowingCastRule();

    @ParameterizedTest
    @CsvSource({"byte,Byte,-128,127", "short,Short,-32768,32767", "int,Integer,-2147483648,2147483647"})
    public void checksBothBoundsInTheBranchThatActuallyExecutes(String type, String owner, long min, long max) {
        String low = owner + ".MIN_VALUE";
        String high = owner + ".MAX_VALUE";
        String fits = "n >= " + low + " && n <= " + high;
        String invalid = "n < " + low + " || n > " + high;
        String cast = "(" + type + ") n";
        String read = "return " + cast + ";";
        String check = "if (" + invalid + ") { return 0; } ";
        assertPair(type, check + read, select("n > " + high, cast));
        assertPair(type, select(fits, cast), select("n < " + low, cast));
        assertPair(type, reject(high + " < n || " + low + " > n", cast), select(high + " < n", cast));
        assertPair(type, select(high + " >= n && " + low + " <= n", cast), select(low + " > n", cast));
        assertPair(type, select("!(" + invalid + ")", cast), select("n <= " + high + " || flag", cast));
        assertPair(type, check + read, reject("n > " + high + " && flag", cast));
        assertPair(type, choose(fits, cast, "0"), choose(fits, "0", cast));
        assertPair(type, choose(invalid, "0", cast), choose(invalid, cast, "0"));
        assertPair(type, select("n >= " + min + "L && n <= " + max + "L", cast), select("n > " + max + "L", cast));
        assertPair(type, select("n > " + (min - 1) + "L && n < " + (max + 1) + "L", cast),
                select("n >= " + min + "L && n <= " + (max + 1) + "L", cast));
        assertPair(type, select("n == " + high, cast), select("n != " + high, cast));
        assertPair(type, reject("n != " + low, cast), reject("n == " + low, cast));
        assertPair(type, check + "other++; " + read, check + "n = other; " + read);
        assertPair(type, check + "n = 1; " + read, check + "n++; " + read);
        assertPair(type, check + read, reject("other > " + high + " || n == 0", cast));
        String copy = check + "return (" + type + ") saved;";
        assertPair(type, "long saved = n; " + copy, "long saved = other; " + copy);
        String convert = "return (" + type + ") ";
        assertPair(type, convert + "Math.max(" + low + ", Math.min(n, " + high + "));",
                convert + "Math.min(n, other);");
        assertPair(type, convert + "Math.min(" + high + ", Math.max(n, " + low + "));",
                convert + "Math.min(n, " + (max + 1) + "L);");
    }

    @Test
    public void comparesWritesAtTheCheckAndUseIncludingCapturedAliases() {
        String guard = "if (n < Short.MIN_VALUE || n > Short.MAX_VALUE) { return 0; } ";
        String read = "return (short) n;";
        assertPair("short", "n = other; " + guard + read, guard + "n = other; " + read);
        assertPair("short", guard + "short s = (short) n; n = other; return s;", guard + "n += other; " + read);
        assertPair("short", guard + "long saved = n; n = other; return (short) saved;",
                "long saved = n; n = other; " + guard + "return (short) saved;");
        assertPair("short", "if (flag) { n = 1; } else { n = -2; } " + read, "if (flag) { n = 1; } " + read);
        assertPair("short", "long v = 1; return (short) v;", "long v = Short.MAX_VALUE; v++; return (short) v;");
        assertPair("short", "if (flag) { n = other; } " + guard + read, guard + "if (flag) { n = other; } " + read);
    }

    public String select(String condition, String value) {
        return "if (" + condition + ") { return " + value + "; } return 0;";
    }

    public String reject(String condition, String value) {
        return "if (" + condition + ") { return 0; } return " + value + ";";
    }

    public String choose(String condition, String first, String second) {
        return "return (" + condition + ") ? " + first + " : " + second + ";";
    }

    public void assertPair(String type, String correct, String risk) {
        String template = "class Numbers { public " + type + " convert(long n, long other, boolean flag) { %s } }";
        assertThat(RuleTests.lines(rule, template.formatted(correct))).as(correct).isEmpty();
        assertThat(RuleTests.lines(rule, template.formatted(risk))).as(risk).containsExactly(1);
    }
}
