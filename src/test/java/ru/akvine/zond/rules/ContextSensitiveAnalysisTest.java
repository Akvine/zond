package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;
import ru.akvine.zond.rules.flow.FlowAnalysis.Located;

import java.util.List;
import java.util.Map;
import java.util.Set;

class ContextSensitiveAnalysisTest {
    private List<Integer> lines(Kind kind, String code) {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java", "class Sample {\n" + code + "}"));
        return FlowAnalysis.of(sources).findings(Set.of(kind)).stream()
                .map(f -> f.finding().node().getBegin().orElseThrow().line - 1).sorted().toList();
    }

    @Test
    public void separatesCallsAndReusesSameInput() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int offset(int n) { return n - 3; }
                int ok() { return 12 / offset(4); }
                int bad() { return 12 / offset(3); }
                int other() { return 12 / offset(5); }
                int again() { return 12 / offset(3); }
                """)).containsExactly(3, 5);
    }

    @Test
    public void returnUsesRangeIncludingHoles() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int choose(int n) { return n == 0 ? 1 : 0; }
                int run(int n) {
                    if (n == 0) return 7 / choose(n);
                    return 8 / choose(n);
                }
                """)).containsExactly(4);
        assertThat(lines(CONSTANT_CONDITION, """
                int plus(int n) { return n + 1; }
                boolean check(int n) {
                    if (n < 0 || n >= 9) return false;
                    return plus(n) > 9;
                }
                """)).containsExactly(4);
    }

    @Test
    public void relationBetweenActualsIsTranslatedToParameters() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int diff(int a, int b) { return a - b; }
                int same(int x) { return 1 / diff(x, x); }
                int related(int x, int y) { if (x != y) return 0; return 2 / diff(x, y); }
                int unknown(int x, int y) { return 3 / diff(x, y); }
                int changed(int x) { return 4 / diff(x, ++x); }
                """)).containsExactly(2, 3);
    }

    @Test
    public void preservesParameterWidthAndDoesNotInventIntegerDivision() {
        assertThat(lines(DIVISION_BY_ZERO, """
                long plus(long v) { return v + 1; }
                double quotient(double v) { return v / 0; }
                long run() { return 5 / (plus(2147483647) - 2147483648L); }
                double other() { return quotient(10); }
                """)).containsExactly(3);
    }

    @Test
    public void booleanResultPrunesOnlyTheInfeasiblePath() {
        assertThat(lines(DIVISION_BY_ZERO, """
                boolean allowed(int n) { return n > 0; }
                int run(int n) {
                    if (n <= 0) return 1;
                    if (!allowed(n)) return 4 / 0;
                    return 5 / 0;
                }
                """)).containsExactly(5);
    }

    @Test
    public void definiteAndPossibleNullAreSeparated() {
        String code = """
                String find(boolean active) { return active ? "yes" : null; }
                int safe() { return find(true).length(); }
                int bad() { return find(false).length(); }
                int unknown(boolean active) { return find(active).length(); }
                """;
        assertThat(lines(NULL_DEREFERENCE, code)).containsExactly(3);
        assertThat(lines(POSSIBLE_NULL_DEREFERENCE, code)).containsExactly(4);
    }

    @Test
    public void nullPassedThroughIdentityAndGuard() {
        assertThat(lines(NULL_DEREFERENCE, """
                String echo(String x) { return x; }
                String normalize(String x) { if (x == null) return null; return x.trim(); }
                int bad() { return echo(null).length(); }
                int alsoBad() { return normalize(null).length(); }
                int safe() { return normalize("ok").length(); }
                """)).containsExactly(3, 4);
    }

    @Test
    public void conditionalNullArgumentAtCallSiteOnly() {
        assertThat(lines(NULL_ARGUMENT, """
                int read(boolean use, String text) { return use ? text.length() : 0; }
                int safe() { return read(false, null); }
                int bad() { return read(true, null); }
                int fine() { return read(true, "ok"); }
                """)).containsExactly(3);
    }

    @Test
    public void conditionalThrowChangesReachability() {
        assertThat(lines(UNREACHABLE_CODE, """
                void require(boolean valid) { if (!valid) throw new IllegalArgumentException(); }
                int bad() { require(false); return 1; }
                int safe() { require(true); return 2; }
                int unknown(boolean flag) { require(flag); return 3; }
                """)).containsExactly(2);
    }

    @Test
    public void differentArrayLengthsAndReturnValues() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int[] create(int count) { return new int[count]; }
                int read(int[] values, int index) { return values[index]; }
                int safe() { return read(new int[3], 2); }
                int bad() { return read(new int[2], 2); }
                int fromReturn() { return create(2)[2]; }
                int unknown(int[] a) { return read(a, 2); }
                """)).containsExactly(4, 5);
    }

    @Test
    public void diagnosticsFollowCrossFileChainToFaultyCaller() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "Controller.java", """
                        class Controller {
                            Service service;
                            int ok() { return service.get(8); }
                            int broken() { return service.get(7); }
                        }
                        """,
                "Service.java", "class Service { int get(int n) { return Bridge.load(n - 7); } }",
                "Bridge.java", "class Bridge { static int load(int d) { return Repo.fetch(d); } }",
                "Repo.java", "class Repo { static int fetch(int d) { return 42 / d; } }"));
        List<Located> issues = FlowAnalysis.of(sources).findings(Set.of(DIVISION_BY_ZERO));
        assertThat(issues).singleElement().satisfies(issue -> {
            assertThat(issue.file().path().getFileName().toString()).isEqualTo("Controller.java");
            assertThat(issue.finding().node().getBegin().orElseThrow().line).isEqualTo(4);
            assertThat(issue.finding().message()).contains("get", "load", "fetch");
        });
    }

    @Test
    public void onlyTransferFieldFactsForSameReceiver() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int mode;
                int divisor() { return mode; }
                int same() { mode = 0; return 42 / this.divisor(); }
                int other(Sample peer) { mode = 0; return 42 / peer.divisor(); }
                int updated() { mode = 1; return 42 / divisor(); }
                """)).containsExactly(3);
    }

    @Test
    public void optionalStateFollowsParameter() {
        assertThat(lines(EMPTY_OPTIONAL, """
                String read(java.util.Optional<String> opt) { return opt.get(); }
                String run() {
                    java.util.Optional<String> a = Optional.of("x");
                    java.util.Optional<String> b = Optional.empty();
                    read(a);
                    return read(b);
                }
                """)).containsExactly(6);
    }

    @Test
    public void ordinaryBodyErrorsAreNotRepeatedAtEveryCall() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int buggy(int n) { return n / 0; }
                int first() { return buggy(2); }
                int second() { return buggy(3); }
                """)).containsExactly(1);
    }

    @Test
    public void ambiguousDispatchAndVarargsStayConservative() {
        assertThat(lines(DIVISION_BY_ZERO, """
                interface Policy { int adjust(int value); }
                static class A implements Policy { public int adjust(int n) { return n - 1; } }
                static class B implements Policy { public int adjust(int n) { return n + 1; } }
                int choose(Policy p) { return 10 / p.adjust(1); }
                int size(int... values) { return values.length; }
                int varied() { return 1 / size(0); }
                """)).isEmpty();
    }

    @Test
    public void recursionAndRepeatedCallsDoNotPoisonOtherContexts() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int first(int n) { return n == 0 ? 0 : second(n); }
                int second(int n) { return first(n); }
                int unknown(int n) { return 4 / first(n); }
                int zero() { return 5 / first(0); }
                int recursive() { return 6 / second(1); }
                """)).containsExactly(4);
    }

    @Test
    public void annotationsTakePrecedence() {
        String code = """
                @Nullable String value(int n) { return n == 0 ? null : "OK"; }
                int use() { return value(1).length(); }
                """;
        assertThat(lines(POSSIBLE_NULL_DEREFERENCE, code)).containsExactly(2);
        assertThat(lines(NULL_DEREFERENCE, code)).isEmpty();
    }

    @Test
    public void validationRefinesOnlyUnmodifiedArgumentsOnNormalExit() {
        assertThat(lines(CONSTANT_CONDITION, """
                void validate(int n, boolean strict) {
                    if (strict && n <= 0) throw new IllegalArgumentException();
                }
                boolean safe(int n) { validate(n, true); return n > 0; }
                boolean loose(int n) { validate(n, false); return n > 0; }
                void replace(int n) { n = 1; }
                boolean noWriteBack(int n) { replace(n); return n == 1; }
                void check(int x, int y) { if (x == 0) throw new IllegalStateException(); }
                boolean changed(int x, int y) { check(x, x = y); return x != 0; }
                """)).containsExactly(4);
    }

    @Test
    public void normalExitRespectsRangeHolesAcrossWrappers() {
        assertThat(lines(CONSTANT_CONDITION, """
                void ensure(int value) { if (value == 0) throw new IllegalArgumentException(); }
                void wrapper(int v) { ensure(v); }
                boolean run(int n) { wrapper(n); return n != 0; }
                """)).containsExactly(3);
    }

    @Test
    public void laterArgumentCannotRefineAnOverwrittenVariable() {
        assertThat(lines(NULL_DEREFERENCE, """
                void consume(String a, String b) { a.length(); }
                int run(String s) { consume(s, s = null); return s.length(); }
                """)).containsExactly(2);
    }

    @Test
    public void failingBranchDoesNotStopSuccessfulReturn() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int require(boolean valid) { if (!valid) throw new IllegalArgumentException(); return 1; }
                int run(boolean select) {
                    int d = select ? require(false) : 0;
                    return 2 / d;
                }
                """)).containsExactly(4);
    }

    @Test
    public void cacheDistinguishesCollectionsAndInvalidatesAfterChange() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int divisor(java.util.List<String> values) { return values.isEmpty() ? 0 : 1; }
                int run(java.util.List<String> values) {
                    if (values.isEmpty()) return 1 / divisor(values);
                    values.clear();
                    return 2 / divisor(values);
                }
                int other(java.util.List<String> values) {
                    if (!values.isEmpty()) return 3 / divisor(values);
                    values.add("ok");
                    return 4 / divisor(values);
                }
                """)).containsExactly(3, 5);
    }

    @Test
    public void returnValuePropagatesThroughFourCalls() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int a(int n) { return b(n); }
                int b(int n) { return c(n); }
                int c(int n) { return d(n); }
                int d(int n) { return n - 42; }
                int safe() { return 100 / a(41); }
                int broken() { return 100 / a(42); }
                """)).containsExactly(6);
    }

    @Test
    public void arrayLengthRelationCrossesMethodBoundary() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int read(int[] data, int index) { return data[index]; }
                int run(int[] values, int n) {
                    if (n >= values.length) return read(values, n);
                    if (n >= 0) return read(values, n);
                    return 0;
                }
                """)).containsExactly(3);
    }

    @Test
    public void optionalFactoryAsArgument() {
        assertThat(lines(EMPTY_OPTIONAL, """
                String read(java.util.Optional<String> opt) { return opt.get(); }
                String ok() { return read(java.util.Optional.of("x")); }
                String fail() { return read(java.util.Optional.empty()); }
                """)).containsExactly(3);
    }

    @Test
    public void sameSiteInDifferentCallersDoesNotShareValues() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int subtract(int n) { return n - 5; }
                int wrapper(int n) { return subtract(n); }
                int a() { return 12 / wrapper(5); }
                int b() { return 12 / wrapper(6); }
                int c() { return 12 / wrapper(5); }
                """)).containsExactly(3, 5);
    }

    @Test
    public void methodBudgetFallsBackWithoutReusingAnUnrelatedCase() {
        StringBuilder code = new StringBuilder("int id(int n) { return n; }\n");
        for (int i = 0; i < 50; i++) {
            code.append("int run").append(i).append("() { return 7 / id(").append(i).append("); }\n");
        }
        code.append("int last() { return 7 / id(0); }\n");
        assertThat(lines(DIVISION_BY_ZERO, code.toString())).containsExactly(2, 52);
    }

    @Test
    public void callbackBodyIsNotExecutedAsPartOfCallingMethod() {
        assertThat(lines(DIVISION_BY_ZERO, """
                Runnable later(int divisor) { return () -> log(1 / divisor); }
                void prepare() { later(0); }
                """)).isEmpty();
    }

    @Test
    public void confidenceReflectsUnknownFlag() {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java", """
                class Sample {
                    int read(boolean use, String text) { return use ? text.length() : 0; }
                    int unknown(boolean use) { return read(use, null); }
                    int certain() { return read(true, null); }
                }
                """));
        assertThat(FlowAnalysis.of(sources).findings(Set.of(NULL_ARGUMENT)))
                .extracting(issue -> issue.finding().confidence())
                .containsExactly(ru.akvine.zond.enums.Confidence.PROBABLE, ru.akvine.zond.enums.Confidence.CONFIRMED);
    }

    @Test
    public void sameObjectFieldFactsDoNotSurviveReplacement() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int[] data;
                int length() { return data.length; }
                int run() {
                    data = new int[2];
                    int a = 1 / length();
                    data = new int[0];
                    return a / length();
                }
                """)).containsExactly(7);
    }

    @Test
    public void overloadsWithEqualNamesAndArityHaveIndependentSummaries() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private int adjust(int value) { return value - 1; }
                private int adjust(String value) { return 1; }
                int safe() { return 5 / adjust("one"); }
                int bad() { return 5 / adjust(1); }
                """)).containsExactly(4);
    }

    @Test
    public void constructorWithThisCanChangeFieldsAndInvalidateComparisons() {
        assertThat(lines(CONSTANT_CONDITION, """
                int version;
                static class Update { Update(Sample s) { s.version++; } }
                boolean changed() {
                    int before = version;
                    new Update(this);
                    return before == version;
                }
                """)).isEmpty();
    }

    @Test
    public void argumentMutationIsIndependentOfTheCalleesOwnFields() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int mode;
                static void change(Sample s) { s.mode = 1; }
                int read() { return mode; }
                int run() { mode = 0; change(this); return 42 / read(); }
                """)).isEmpty();
    }
}
