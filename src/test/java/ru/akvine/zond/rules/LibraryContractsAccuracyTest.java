package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ArrayMethodsRule;
import ru.akvine.zond.rules.logical.CheckReturnValueRule;
import ru.akvine.zond.rules.logical.CompareToEqualsOneRule;
import ru.akvine.zond.rules.logical.EqualsHashCodeRule;
import ru.akvine.zond.rules.logical.EqualsWrongSignatureRule;
import ru.akvine.zond.rules.logical.FloatingPointEqualityRule;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.logical.ReferenceEqualityRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class LibraryContractsAccuracyTest {
    @Test
    public void arrayMethodsDistinguishTheDeclaredTypeAndBuilderOverloads() {
        String code = """
                class Render {
                    void show(int[] ids, char[] text, Object object, StringBuilder b) {
                        ids.equals(object);
                        ids.equals(new int[0]);
                        b.append(text);
                        new StringBuilder().append(ids);
                        b.append((Object) ids);
                        b.append(java.util.Arrays.toString(ids));
                    }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code)).containsExactly(4, 6);
    }

    @Test
    public void formatArgumentsRespectVarargsIndexesAndReuse() {
        String code = """
                class Format {
                    void show(Object[] args, int[] ids) {
                        String.format("%s %s", args);
                        String.format("%s %s", args, 1);
                        String.format("%2$s %<s", 1, args);
                        String.format("%% %n %1$s", "text", ids);
                        "%s".formatted(ids);
                        System.out.printf("%d %s", 1, new Exception().getStackTrace());
                        String.format("%s", new int[][] {{1}});
                        String.format("%s", new byte[1]);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code)).containsExactly(4, 5, 7, 8, 10);
    }

    @Test
    public void joinerDoesNotExpandAnArrayInsideAnAlreadyPopulatedVararg() {
        String code = """
                import com.google.common.base.Joiner;
                class Words {
                    void join(Joiner words, Object[] tail) {
                        words.join(tail);
                        words.join("one", "two", tail);
                        words.join("one", "two", "three", tail);
                        words.join("one", "two", new long[4]);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code)).containsExactly(6, 7);
    }

    @Test
    public void booleanReferencesCanHaveEqualValuesWithoutIdentity() {
        String code = """
                class Flags {
                    boolean compare(Boolean first, Boolean second, boolean primitive) {
                        boolean different = first != second;
                        boolean unboxed = first == primitive;
                        boolean canonical = first == Boolean.TRUE;
                        Boolean local = true;
                        boolean known = local == Boolean.FALSE;
                        return first == second || first.equals(second);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).containsExactly(3);
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), """
                class Value {
                    boolean primitive(boolean a, boolean b) { return a == b; }
                    boolean text(String a, String b) { return a == b; }
                }
                """)).containsExactly(3);
    }

    @Test
    public void finalStringBoundDoesNotLeakToUnboundedParameters() {
        String code = """
                class Values<K extends String, U> {
                    boolean test(K a, K b, U c, U d) {
                        boolean same = a == b;
                        boolean empty = a == null;
                        return c == d;
                    }
                }
                """;
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).containsExactly(3);
    }

    @Test
    public void orderingChecksDoNotBreakIdentityGuardsInCompareTo() {
        String code = """
                class Rank implements Comparable<Rank> {
                    public boolean equals(Object input) { return input instanceof Rank; }
                    public int hashCode() { return 1; }
                    public int compareTo(Rank r) { return this == r ? 0 : -1; }
                    int priority(Rank r) { return this == r ? 0 : -1; }
                }
                """;
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).containsExactly(5);
    }

    @Test
    public void signChecksAndAdditionAreDifferentOperations() {
        String code = """
                class Sort {
                    void run(Integer count, boolean a, boolean b, Character c, Short s) {
                        boolean equal = count.compareTo(2) == -1;
                        boolean ordered = Boolean.compare(a, b) == -1;
                        boolean negative = count.compareTo(3) <= -1;
                        int invalid = count.compareTo(1) + count.compareTo(3);
                        boolean badChar = c.compareTo('a') == 1;
                        boolean badShort = s.compareTo((short) 42) == -1;
                        int ok = Math.abs(count.compareTo(1));
                    }
                }
                """;
        assertThat(RuleTests.lines(new CompareToEqualsOneRule(), code)).containsExactly(6, 7, 8);
    }

    @Test
    public void abstractEqualityRequiresAContractButHashOnlyIsAdvisory() {
        String code = """
                abstract class Base { public abstract boolean equals(Object obj); }
                abstract class Pair {
                    public abstract boolean equals(Object other);
                    public abstract int hashCode();
                }
                abstract class Hasher { public abstract int hashCode(); }
                class HashOnly { public int hashCode() { return 17; } }
                """;
        assertThat(RuleTests.lines(new EqualsHashCodeRule(), code)).containsExactly(1, 7);
    }

    @Test
    public void privateOverloadMayBeTheImplementationOfPublicEquals() {
        String code = """
                class Wrapper {
                    private boolean equals(Wrapper other) { return true; }
                    public boolean equals(Object o) { return o instanceof Wrapper; }
                }
                class Delegating {
                    private boolean equals(Delegating other) { return true; }
                    public boolean equals(Object o) { return o instanceof Delegating d && equals(d); }
                }
                """;
        assertThat(RuleTests.lines(new EqualsWrongSignatureRule(), code)).containsExactly(2);
    }

    @Test
    public void classLiteralsRespectUpperAndLowerBounds() {
        String code = """
                import java.util.Objects;
                class Tokens {
                    final class One {}
                    final class Two {}
                    void matches(Class<? extends Integer> i, Class<? extends String> s, Class<? extends Two> t,
                                 Class<? super Two> lower, Class<?> unknown) {
                        i.equals(s);
                        Objects.equals(t, One.class);
                        Objects.equals(t, Two.class);
                        lower.equals(Object.class);
                        unknown.equals(String.class);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(7, 8);
    }

    @Test
    public void localInterfacesAndBoundsAreDifferentFromStringLiterals() {
        String code = """
                class Labels {
                    interface Code {}
                    interface String {}
                    <X extends Code> void check(X x, String shadow, java.lang.String text) {
                        x.equals("a");
                        shadow.equals("a");
                        text.equals("a");
                        x.equals(null);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(5, 6, 8);
    }

    @Test
    public void predicateInputTypeIsTakenFromTheMatchingStreamOrFunction() {
        String code = """
                import java.util.function.Predicate;
                import java.util.function.Function;
                import java.util.stream.Stream;
                import static java.util.function.Predicate.isEqual;
                class Filter {
                    void accept(Function<Long, Predicate<Integer>> factory) {}
                    void test(Stream<Long> ids, Integer key) {
                        ids.anyMatch(key::equals);
                        ids.allMatch(isEqual(7));
                        ids.filter(Predicate.isEqual(7L));
                        accept(Predicate::isEqual);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(8, 9, 11);
    }

    @Test
    public void floatingLiteralsDoNotRequireATolerance() {
        String code = """
                class Numerics {
                    boolean direct() { return 1.0 == 2.0; }
                    boolean nan() { return Double.NaN == 2.0; }
                    boolean arithmetic() { return 0.1 + 0.2 == 0.3; }
                }
                """;
        assertThat(RuleTests.lines(new FloatingPointEqualityRule(), code)).containsExactly(3, 4);
    }

    @Test
    public void functionMayReturnVoidAndLambdaMayReturnAValue() {
        String code = """
                import java.util.function.Function;
                enum Mapping {
                    KEY;
                    void use(Function<String, Long> mapper, Function<Integer, Void> action) {
                        mapper.apply("a");
                        action.apply(1);
                        Function<String, Long> delegated = text -> mapper.apply(text);
                        try {
                            process();
                        } finally {
                            mapper.apply("shutdown");
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).containsExactly(5);
    }

    @Test
    public void optionalValidationAndImpureFallbackMustSurvive() {
        String code = """
                import java.util.Optional;
                class Config {
                    void use(Optional<String> value) {
                        value.or(() -> Optional.empty());
                        value.or(this::loadAndLog);
                        value.orElseThrow();
                        value.get();
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).containsExactly(4);
    }

    @Test
    public void queryAndMutationOnTheSameReceiverAreDifferent() {
        String code = """
                import java.util.*;
                class Read {
                    void use(Map<Integer, Integer> map, Map.Entry<Integer, Integer> entry, List<?> list) {
                        map.size();
                        map.isEmpty();
                        map.entrySet();
                        map.keySet();
                        map.values();
                        map.containsKey(1);
                        map.containsValue(1);
                        entry.getKey();
                        entry.getValue();
                        entry.setValue(42);
                        list.contains(null);
                        map.put(1, 2);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code))
                .containsExactly(4, 5, 6, 7, 8, 9, 10, 11, 12, 14);
    }

    @Test
    public void toArrayMayWriteIntoAnExistingDestination() {
        String code = """
                import com.google.common.collect.ImmutableList;
                class Copy {
                    void make(ImmutableList<Long> ids, Long[] output) {
                        ids.toArray();
                        ids.toArray(new Long[0]);
                        ids.toArray(Long[]::new);
                        ids.toArray(output);
                        ids.toArray(n -> output);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).containsExactly(4, 5, 6);
    }

    @Test
    public void convertersAndBuildersHaveDifferentEffects() {
        String code = """
                import java.time.format.DateTimeFormatterBuilder;
                import static java.util.concurrent.TimeUnit.MILLISECONDS;
                class Format {
                    void run(DateTimeFormatterBuilder format) {
                        MILLISECONDS.toNanos(20);
                        format.appendZoneId();
                        format.toFormatter();
                        Integer.reverse(3);
                        new Integer(10).doubleValue();
                        Integer.parseInt("10");
                        "abc".codePoints().count();
                        "abc".codePoints().forEach(System.out::println);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).containsExactly(5, 7, 8, 9, 11);
    }

    @Test
    public void readOnlyMethodsOfJdkValuesHaveUsefulResults() {
        String code = """
                class Use {
                    void test(Object user, CharSequence input, Enum<?> state, Throwable failure, Class<?> type) {
                        user.equals(this);
                        user.hashCode();
                        input.length();
                        input.charAt(0);
                        input.subSequence(0, 1);
                        state.name();
                        state.ordinal();
                        failure.fillInStackTrace();
                        failure.initCause(null);
                        failure.getCause();
                        failure.getMessage();
                        failure.getStackTrace();
                        type.desiredAssertionStatus();
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code))
                .containsExactly(3, 4, 5, 6, 7, 8, 9, 12, 13, 14, 15);
    }

    @Test
    public void validationByExceptionAndCustomReceiversDoNotCreateNoise() {
        String code = """
                import java.nio.file.Path;
                class Check {
                    interface Operation { void run() throws Exception; }
                    static class LocalMap { int size() { return 1; } }
                    void run(Path p, LocalMap custom, Class<?> type, Object o) throws Exception {
                        Operation operation = p::toRealPath;
                        type.getMethod("read");
                        Class.forName("java.util.Map");
                        custom.size();
                        try { o.hashCode(); } catch (Exception expected) {}
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).isEmpty();
    }

    @Test
    public void checkReturnValueFollowsResolvedCallsAndOverrideAnnotations() {
        Map<String, String> files = Map.of(
                "Decoder.java", """
                @CheckReturnValue class Decoder {
                    String decode(String input) { return input; }
                    @CanIgnoreReturnValue int touch() { return 1; }
                    void reset() {}
                }
                """,
                "Use.java", """
                class Use {
                    String read(Decoder decoder) {
                        decoder.decode("lost");
                        decoder.touch();
                        decoder.reset();
                        return decoder.decode("kept");
                    }
                }
                """);
        assertThat(RuleTests.checkProject(new CheckReturnValueRule(), files))
                .extracting(Violation::line).containsExactly(3);
    }
}
