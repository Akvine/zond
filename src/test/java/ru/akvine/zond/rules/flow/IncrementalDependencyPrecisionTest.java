package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.MethodStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class IncrementalDependencyPrecisionTest {
    private static final String CODE = """
            package p;
            class Prices {
                static int rate(int amount) { return amount + 2; }
                static int tax(int amount) { final int raw = rate(amount); return raw * 3; }
                static int total() { return tax(10) - 36; }
                static int independent() { return 7; }
            }
            """;

    @TempDir
    public Path temp;

    @Test
    public void changingALeafInvalidatesItsAncestorsAndKeepsIndependentEntries() {
        check(CODE, 0, 0);
        check(CODE.replace("raw", "renamed").replace("rate(amount)", "rate(/* unchanged */ amount)"), 0, 3);
        check(CODE.replace("amount + 2", "amount + 1"), -3, 1);
    }

    private void check(String code, int expected, int hits) {
        MethodStore store = store();
        Map<String, MethodDeclaration> methods = declarations(code);
        IncrementalSummary summaries = summaries(store, methods);
        assertThat(summaries.reuse(methods.get("total")).returned().isConstant(expected)).isTrue();
        assertThat(summaries.reuse(methods.get("independent")).returned().isConstant(7)).isTrue();
        FlowValue value = summaries.reuse(methods.get("tax"), List.of(FlowValue.number(10, 10))).returned();
        assertThat(value.isConstant(36 + expected)).isTrue();
        assertThat(store.hits()).isEqualTo(hits);
        store.save();
        assertThat(store.failed()).isFalse();
    }

    @Test
    public void redirectingAResolvedCallToAnotherOwnerInvalidatesTheCallerEvenForEquivalentBodies() {
        Map<String, MethodDeclaration> methods = declarations(CODE);
        MethodStore first = store();
        summaries(first, methods).reuse(methods.get("total"));
        first.save();
        methods.put("rate", declarations(CODE.replace("Prices", "Other")).get("rate"));
        MethodStore second = store();
        assertThat(summaries(second, methods).reuse(methods.get("total")).returned().isConstant(0)).isTrue();
        assertThat(second.hits()).isZero();
        methods.remove("rate");
        assertThat(summaries(second, methods).reuse(methods.get("total"))).isNull();
    }

    @Test
    public void argumentValuesArePartOfTheKeyAndOperationsFollowJavaIntSemantics() {
        Map<String, MethodDeclaration> methods = declarations("""
                class Bits {
                    static int mix(int first, int second) { return (~first >>> second) + 1; }
                }
                """);
        MethodDeclaration mix = methods.get("mix");
        MethodStore first = store();
        List<FlowValue> input = List.of(FlowValue.number(0, 0), FlowValue.number(33, 33));
        FlowValue result = summaries(first, methods).reuse(mix, input).returned();
        assertThat(result.isConstant(Integer.MIN_VALUE)).isTrue();
        first.save();
        MethodStore second = store();
        IncrementalSummary summaries = summaries(second, methods);
        assertThat(summaries.reuse(mix, List.of(FlowValue.number(-1, -1), input.getLast()))
                .returned().isConstant(1)).isTrue();
        assertThat(second.hits()).isZero();
        assertThat(summaries.reuse(mix, input).returned()).isEqualTo(result);
        assertThat(second.hits()).isOne();
        assertThat(summaries.reuse(mix, List.of(FlowValue.number(0, 1), input.getLast()))).isNull();
    }

    @Test
    public void recursionMutationsDivisionAndAmbiguityFallBackToNormalAnalysis() {
        Map<String, MethodDeclaration> methods = declarations("""
                class Mutable {
                    static int count;
                    static int read() { return count; }
                    static int a() { return b(); }
                    static int b() { return a(); }
                    static int increment() { return count++; }
                    static int divide() { return 5 / 0; }
                    static int delegate() { return missing(); }
                    static synchronized int sync() { return 1; }
                    static int mutate() { int value = 2; value++; return value; }
                }
                """);
        IncrementalSummary summaries = summaries(store(), methods);
        assertThat(methods.values()).allMatch(method -> summaries.reuse(method) == null);
    }

    @Test
    public void repeatedNestedCallsHaveABoundedExpansionCost() {
        StringBuilder code = new StringBuilder("class Tree { static int v0() { return 1; }");
        for (int i = 1; i < 16; i++) {
            String call = "v" + (i - 1) + "()";
            code.append("static int v").append(i).append("() { return ").append(call)
                    .append(" + ").append(call).append("; }");
        }
        Map<String, MethodDeclaration> methods = declarations(code.append('}').toString());
        IncrementalSummary summaries = summaries(store(), methods);
        assertThat(summaries.reuse(methods.get("v15"))).isNull();
        assertThat(summaries.reuse(methods.get("v2")).returned().isConstant(4)).isTrue();
    }

    private MethodStore store() {
        return new MethodStore(temp, temp.resolve("cache"), 1);
    }

    private IncrementalSummary summaries(MethodStore store, Map<String, MethodDeclaration> methods) {
        return new IncrementalSummary(store, call -> Optional.ofNullable(methods.get(call.getNameAsString())));
    }

    private Map<String, MethodDeclaration> declarations(String code) {
        CompilationUnit unit = StaticJavaParser.parse(code);
        return unit.findAll(MethodDeclaration.class).stream()
                .collect(Collectors.toMap(MethodDeclaration::getNameAsString, Function.identity()));
    }

    @Test
    public void conditionAndBothAlternativesParticipateInTheDependencyKey() {
        String tariff = """
                class Tariffs {
                    public static boolean valid(int units, boolean active) {
                        return active && (units > 0 || units == -1);
                    }
                    public static int apply(int units, boolean active) {
                        final boolean allowed = valid(units, active);
                        if (!allowed) {
                            return fallback();
                        }
                        if (units >= 100) {
                            return 10;
                        } else {
                            return units == -1 ? 0 : units * 2;
                        }
                    }
                    public static int fallback() { return 9; }
                    public static int total() { return apply(2, true); }
                }
                """;
        Map<String, MethodDeclaration> methods = declarations(tariff);
        MethodStore first = store();
        IncrementalSummary summaries = summaries(first, methods);
        assertThat(summaries.reuse(methods.get("total")).returned().isConstant(4)).isTrue();
        for (int units : List.of(-2, -1, 0, 1, 99, 100, 200)) {
            for (boolean active : List.of(true, false)) {
                int flag = active ? 1 : 0;
                int expected = !active || units < -1 || units == 0 ? 9 : units >= 100 ? 10 : units == -1 ? 0 : units * 2;
                FlowValue result = summaries.reuse(methods.get("apply"),
                        List.of(FlowValue.number(units, units), FlowValue.number(flag, flag))).returned();
                assertThat(result.isConstant(expected)).as("units = %d, active = %s", units, active).isTrue();
            }
        }
        first.save();
        MethodStore second = store();
        assertThat(summaries(second, methods).reuse(methods.get("total")).returned().isConstant(4)).isTrue();
        assertThat(second.hits()).isOne();
        Map<String, MethodDeclaration> changed = declarations(tariff.replace("return 9;", "return 7;"));
        assertThat(summaries(second, changed).reuse(changed.get("total")).returned().isConstant(4)).isTrue();
        assertThat(second.hits()).isOne();
        Map<String, MethodDeclaration> reversed = declarations(tariff.replace("units > 0", "units > 10"));
        assertThat(summaries(second, reversed).reuse(reversed.get("total")).returned().isConstant(9)).isTrue();
        assertThat(second.hits()).isOne();
    }

    @Test
    public void conditionWithEffectsOrExceptionalExitRemainsWithTheInterpreter() {
        Map<String, MethodDeclaration> methods = declarations("""
                class Control {
                    static int value;
                    public static int update(boolean enabled) {
                        if (enabled) { value++; }
                        return 1;
                    }
                    public static boolean partial(boolean enabled) {
                        if (enabled) { throw new IllegalStateException(); }
                        return false;
                    }
                    public static int unsafe(boolean enabled) { return enabled ? 1 : value++; }
                }
                """);
        IncrementalSummary summaries = summaries(store(), methods);
        assertThat(methods.values()).allMatch(method ->
                summaries.reuse(method, List.of(FlowValue.number(1, 1))) == null);
    }

    @Test
    public void constantDependenciesInvalidateOnlyTheirRealConsumers() {
        String code = """
                final class Tariff {
                    private static final int STEP = 1;
                    private static final int RATE = STEP + 1;
                    private static final int UNUSED = 7;

                    private int rate(int STEP) { return STEP + Tariff.RATE; }
                    public int tax(int amount) { return rate(amount) * 3; }
                    public int total() { return this.tax(10) - 36; }
                    public int independent() { return 7; }
                }
                """;
        check(code, 0, 0);
        check(code.replace("UNUSED = 7", "UNUSED = 8"), 0, 3);
        check(code.replace("STEP = 1", "STEP = 0"), -3, 1);
    }

    @Test
    public void statefulOrVirtualReceiversAndNonConstantInitializersAreNotCompiled() {
        Map<String, MethodDeclaration> methods = declarations("""
                class Options {
                    static final int FIRST = Options.SECOND;
                    static final int SECOND = Options.FIRST;
                    static final int DYNAMIC = read();
                    final int state = 3;
                    Options delegate;
                    public int virtual() { return 7; }
                    private static int read() { return 1; }
                    public final int invalid() { return FIRST; }
                    public final int configured() { return DYNAMIC; }
                    public final int field() { return state; }
                    public final int forward() { return delegate.constant(); }
                    public final int constant() { return 42; }
                }
                """);
        IncrementalSummary summaries = summaries(store(), methods);
        for (String name : List.of("virtual", "invalid", "configured", "field", "forward")) {
            assertThat(summaries.reuse(methods.get(name))).as(name).isNull();
        }
        assertThat(summaries.reuse(methods.get("constant")).returned().isConstant(42)).isTrue();
    }
}
