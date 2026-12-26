package ru.akvine.zond.rules.support;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class ConstantArithmeticPrecisionTest {
    @Test
    public void keepsAdjacentLongValuesDistinctBeyondDoublePrecision() {
        long first = 9_007_199_254_740_992L;
        assertThat(ConstantValues.same(first, first + 1)).isFalse();
        assertThat(ConstantValues.same(Long.MAX_VALUE - 1, Long.MAX_VALUE)).isFalse();
        assertThat(ConstantValues.same(first, (double) first)).isTrue();
        checks("9223372036854775807L + 1L", Long.MAX_VALUE + 1L);
        checks("9223372036854775806L == 9223372036854775807L", false);
    }

    @Test
    public void appliesJavaWidthsBeforeAssignmentAndOnEachOperation() {
        checks("-(-2147483648) / 2", (long) (-Integer.MIN_VALUE / 2));
        checks("(long) (2147483647 + 1)", (long) (Integer.MAX_VALUE + 1));
        checks("(long) 2147483647 + 1", (long) Integer.MAX_VALUE + 1);
        checks("(-2147483648 / -1) - 1", (long) (Integer.MIN_VALUE / -1 - 1));
        checks("(byte) 255", (long) (byte) 255);
        checks("(char) -1", (long) (char) -1);
        checks("(int) (1.0 / 0.0)", (long) Integer.MAX_VALUE);
        checks("(long) (0.0 / 0.0)", 0L);
        assertThat(ConstantValues.evaluate(expression("100 / (4 - 4)"))).isEmpty();
    }

    @Test
    public void bitwiseOperationsUseIntOrLongWidthAndMaskTheShiftDistance() {
        checks("1 << 32L", (long) (1 << 32L));
        checks("1L << 32", 1L << 32);
        checks("1 << -1", (long) (1 << -1));
        checks("-1 >>> 1", (long) (-1 >>> 1));
        checks("-1L >>> 1", -1L >>> 1);
        checks("~0 >>> 24", (long) (~0 >>> 24));
        checks("(0xff & 0x7f) | (5 ^ 3)", (long) ((0xff & 0x7f) | (5 ^ 3)));
        checks("true ^ false", true);
        checks("false | true", true);
        checks("true & false", false);
        assertThat(ConstantValues.intWidth(expression("1 << 35L"))).isTrue();
        assertThat(ConstantValues.intWidth(expression("1L << 35"))).isFalse();
    }

    @Test
    public void roundsEachFloatOperationAndHonoursInfinityNanAndSignedZero() {
        checks("16777216f + 1f == 16777216f", 16777216f + 1f == 16777216f);
        checks("16777216f + 1d == 16777216f", 16777216f + 1d == 16777216f);
        checks("16777217L == 16777216f", 16777217L == 16777216f);
        checks("0x1.000002p0f * 0x1.000002p0f", (double) (0x1.000002p0f * 0x1.000002p0f));
        checks("0.1f + 0.2f", (double) (0.1f + 0.2f));
        checks("1.0f / -0.0f", Double.NEGATIVE_INFINITY);
        checks("(0.0 / 0.0) != (0.0 / 0.0)", true);
        checks("0.0 == -0.0", true);
        checks("5.5 % 2.0", 5.5 % 2.0);
    }

    @Test
    public void preservesDeclaredWidthsOfAliasesAndJavaStringConversions() {
        assigned("long amount = 2147483647;", "amount + 1", 2147483648L);
        assigned("float amount = 16777217;", "amount - 16777216", (double) ((float) 16777217 - 16777216));
        assigned("char prefix = 65;", "prefix + \".timeout\"", "A.timeout");
        assigned("float rate = 0.1f;", "\"rate=\" + rate", "rate=" + 0.1f);
        checks("\"k\" + 'x' + \".-\" + \"dev\".charAt(2)", "kx.-v");
        checks("\"k\" + ('x' + 1)", "k" + ('x' + 1));
        checks("\"duration=\" + (true ? 1 : 2.5d)", "duration=" + (true ? 1 : 2.5d));
    }

    @Test
    public void comparesUnboxedNumbersButDoesNotGuessBoxedReferenceIdentity() {
        assigned("Integer n = 1234;", "n == 1234", true);
        assertThat(ConstantValues.condition(returned("Integer a = 1234; Integer b = 1234;", "a == b"))).isEmpty();
        assertThat(ConstantValues.condition(returned("Long a = 12L; Long b = 12L;", "a != b"))).isEmpty();
    }

    @Test
    public void matchesJavaCompilerAcrossNumericPromotions(@TempDir Path root) throws Exception {
        List<String> operands = List.of("-2147483648", "0x7fff_ffff", "-1L", "0x8000000000000000L",
                "(byte) 0xf0", "'X'", "1.1f", "0x1.000002p+2f", "0x1.0p100", "0.1d");
        List<String> sources = new ArrayList<>();
        for (String left : operands) {
            for (String right : operands) {
                for (String operator : List.of("+", "-", "*", "/", "%", "<", "==")) {
                    sources.add("(" + left + ") " + operator + " (" + right + ")");
                }
            }
        }
        sources.addAll(List.of("Integer.MIN_VALUE / -1", "Long.MAX_VALUE + 1", "Float.MAX_VALUE * 2f",
                "Double.NaN == Double.NaN", "Double.POSITIVE_INFINITY > 0", "Float.NEGATIVE_INFINITY < 0",
                "Long.SIZE - 1", "Byte.BYTES << 8", "Character.MAX_VALUE + 1", "Math.PI * 2",
                "\"symbol=\" + (true ? 'a' : 1_000_000)", "\"symbol=\" + (false ? 'a' : 65)"));
        String oracle = "public final class Oracle { public static Object[] results() { return new Object[]{"
                + String.join(",\n", sources) + "}; } }";
        Path java = Files.writeString(root.resolve("Oracle.java"), oracle);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-d", root.toString(),
                java.toString())).isZero();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{root.toUri().toURL()}, null)) {
            Object[] results = (Object[]) loader.loadClass("Oracle").getMethod("results").invoke(null);
            for (int index = 0; index < results.length; index++) {
                String source = sources.get(index);
                Object expected = normalized(results[index]);
                checks(source, expected);
                if (expected instanceof Long integral) {
                    assertThat(ConstantOperations.number(expression(source))).as(source).isEqualTo(integral);
                }
            }
        }
    }

    private Object normalized(Object result) {
        if (result instanceof Integer number) {
            return number.longValue();
        }
        if (result instanceof Float number) {
            return number.doubleValue();
        }
        return result;
    }

    @Test
    public void builtInConstantsRequireTheJdkClassAndAnUnshadowedName() {
        Expression custom = StaticJavaParser.parse("""
                class Integer {
                    public static final int MAX_VALUE = 2;
                    public int read() { return Integer.MAX_VALUE; }
                }
                """).findFirst(ReturnStmt.class).orElseThrow().getExpression().orElseThrow();
        assertThat(ConstantValues.evaluate(custom)).contains(2L);
        assertThat(ConstantOperations.number(custom)).isEqualTo(2L);
        assertThat(ShiftBounds.constant(returned("Custom Long = get();", "Long.SIZE"))).isEmpty();
        checks("java.lang.Integer.MAX_VALUE", (long) Integer.MAX_VALUE);
        assigned("int Integer = 4;", "java.lang.Integer.MIN_VALUE", (long) Integer.MIN_VALUE);
    }

    @Test
    public void recognisesOnlyExpressionsBlockedByTheShortCircuitOrLoopCondition() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Demo {
                    public void check(boolean flag) {
                        boolean a = true || blocked();
                        boolean b = false && blocked();
                        boolean c = false || executed();
                        boolean d = flag && possible();
                        while ("never".isEmpty()) { blocked(); }
                        do { executed(); } while (false);
                        for (int n = init(); "abc".isEmpty(); update()) { blocked(); }
                    }
                }
                """);
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            boolean skipped = Set.of("blocked", "update").contains(call.getNameAsString());
            assertThat(ConstantValues.isUnreachable(call, unit)).as(call.toString()).isEqualTo(skipped);
        }
    }

    private void checks(String source, Object expected) {
        assertThat(ConstantValues.evaluate(expression(source))).as(source).contains(expected);
    }

    private Expression expression(String source) {
        return StaticJavaParser.parseExpression(source);
    }

    private void assigned(String declaration, String source, Object expected) {
        assertThat(ConstantValues.evaluate(returned(declaration, source))).as(source).contains(expected);
    }

    private Expression returned(String declaration, String source) {
        CompilationUnit unit = StaticJavaParser.parse("class Sample { public Object run() { " + declaration
                + " return " + source + "; } }");
        return unit.findFirst(ReturnStmt.class).orElseThrow().getExpression().orElseThrow();
    }
}
