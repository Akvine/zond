package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ComparatorContractRule;
import ru.akvine.zond.rules.logical.CompareBySubtractionRule;
import ru.akvine.zond.rules.performance.LinkedListGetInLoopRule;

import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class OrderingPrecisionTest {
    private static String ordering(String type, String body) {
        return """
                import java.util.*;
                class Results {
                    public Comparator<%s> byValue() {
                        return (a, b) -> %s;
                    }
                }
                """.formatted(type, body);
    }

    private static String loop(String input, String operation) {
        return """
                import java.util.*;
                class Sales {
                    public void verify(List<Integer> source) {
                        %s
                        int count = entries.size();
                        for (int i = 0; i < count; ++i) {
                            %s
                        }
                    }
                }
                """.formatted(input, operation);
    }

    @Test
    public void verifiesSignedOverflowAndNarrowingAtRuntime() {
        Comparator<Integer> subtraction = (a, b) -> a - b;
        Comparator<Long> narrow = (a, b) -> (int) (a - b);
        assertThat(subtraction.compare(Integer.MIN_VALUE, Integer.MAX_VALUE)).isPositive();
        assertThat(narrow.compare(0L, 1L << 32)).isZero();
        assertThat(Integer.compare(Integer.MIN_VALUE, Integer.MAX_VALUE)).isNegative();
        assertThat(Long.compare(0L, 1L << 32)).isNegative();
    }

    @ParameterizedTest
    @ValueSource(strings = {"a - b", "{ int delta = a - b; return delta; }",
            "a.equals(b) ? 0 : a - b", "(byte) ((a & 255) - (b & 255))"})
    public void followsComparatorReturnsAndNarrowingCasts(String body) {
        CompareBySubtractionRule rule = new CompareBySubtractionRule();
        assertThat(RuleTests.lines(rule, ordering("Integer", body))).containsExactly(4);
        assertThat(RuleTests.lines(rule, ordering("Integer", "Integer.compare(a,b)"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Short", "Byte", "Character"})
    public void accountsForPromotionOfSmallOperandsToInt(String type) {
        assertThat(RuleTests.lines(new CompareBySubtractionRule(), ordering(type, "a - b"))).isEmpty();
    }

    @Test
    public void boundedDifferencesDoNotOverflowButIdenticallyNamedMethodsCan() {
        CompareBySubtractionRule rule = new CompareBySubtractionRule();
        assertThat(RuleTests.lines(rule, ordering("String", "a.length() - b.length()"))).isEmpty();
        assertThat(RuleTests.lines(rule, ordering("List<Integer>", "a.size() - b.size()"))).isEmpty();
        assertThat(RuleTests.lines(rule, ordering("long[]", "a.length - b.length"))).isEmpty();
        String dangerous = ordering("Measure", "a.length() - b.length()") + "record Measure(int length) {}";
        assertThat(RuleTests.lines(rule, dangerous)).containsExactly(4);
        assertThat(RuleTests.lines(rule, ordering("Integer", "(a & 31) - (b & 31)"))).isEmpty();
        assertThat(RuleTests.lines(rule, ordering("Integer", "a % 30 - b % 30"))).isEmpty();
    }

    @Test
    public void fieldLambdasHaveIndependentParametersAndLocalWrites() {
        String code = """
                import java.util.Comparator;
                class Order {
                    private final int result = 5;
                    public final Comparator<Integer> first = (a,b) -> { int result = a - b; return result; };
                    public final Comparator<Short> second = (a,b) -> { int result = a - b; return result; };
                    public final Comparator<Integer> third = (a,b) -> {
                        int result = a - b;
                        result = Integer.compare(a,b);
                        return result;
                    };
                }
                """;
        assertThat(RuleTests.lines(new CompareBySubtractionRule(), code)).containsExactly(4);
    }

    @Test
    public void comparatorParameterIsDifferentFromAnArbitraryCallbackNamedSort() {
        String code = """
                import java.util.*;
                import java.util.function.IntBinaryOperator;
                class Callbacks {
                    public void sort(IntBinaryOperator function) {}
                    public void apply(Comparator<Integer> order) {}
                    public void start() {
                        sort((a,b) -> a - b);
                        sort((a,b) -> a > b ? 1 : -1);
                        apply((a,b) -> a - b);
                        apply((a,b) -> a > b ? 1 : -1);
                    }
                }
                """;
        assertThat(RuleTests.lines(new CompareBySubtractionRule(), code)).containsExactly(9);
        assertThat(RuleTests.lines(new ComparatorContractRule(), code)).containsExactly(10);
    }

    @Test
    public void detectsBrokenContractInAMultiStatementMethod() {
        String code = """
                class Rank implements Comparable<Rank> {
                    public int score;
                    public int compareTo(Rank other) {
                        if (score > other.score) { return 1; }
                        return -1;
                    }
                }
                """;
        ComparatorContractRule rule = new ComparatorContractRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(3);
        assertThat(RuleTests.lines(rule, code.replace("return -1;", "return score == other.score ? 0 : -1;"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "3", "entries.size() - 1", "count - 3", "i & 3", "i % 7",
            "Math.min(3, i)", "Math.max(i, count - 4)", "count - (i & 3) - 1"})
    public void accessRemainsNearOneEndOfADoublyLinkedList(String index) {
        String init = "List<Integer> entries = new LinkedList<>(source);";
        String code = loop(init, "entries.get(" + index + ");");
        assertThat(RuleTests.lines(new LinkedListGetInLoopRule(), code)).isEmpty();
    }

    @Test
    public void followsTheInstanceUsedAtTheReadIncludingReassignment() {
        String linked = "List<Integer> entries = new LinkedList<>(source);";
        String alias = linked + " List<Integer> one = entries; List<Integer> two = one;";
        String replaced = linked + " entries = new ArrayList<>(source);";
        LinkedListGetInLoopRule rule = new LinkedListGetInLoopRule();
        for (String op : List.of("get(i)", "set(count/2, i)", "add(i, i)", "listIterator(i)")) {
            assertThat(RuleTests.lines(rule, loop(alias, "two." + op + ";"))).as(op).containsExactly(7);
            assertThat(RuleTests.lines(rule, loop(replaced, "entries." + op + ";"))).as(op).isEmpty();
        }
        assertThat(RuleTests.lines(rule, loop(linked, "entries.remove(Integer.valueOf(i));"))).isEmpty();
        assertThat(RuleTests.lines(rule, loop(linked, "entries.get(i); break;"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Integer.bitCount(a) - Integer.bitCount(b)",
            "Integer.numberOfTrailingZeros(a) - Integer.numberOfLeadingZeros(b)",
            "Integer.signum(a) - Integer.signum(b)", "(a >>> 1) - (b >>> 1)",
            "StrictMath.floorMod(a, 71) - StrictMath.floorMod(b, 71)",
            "Math.floorMod(a, -52) - Math.floorMod(b, -52)"})
    public void boundsTheActualJdkResultBeforeSubtracting(String comparison) {
        CompareBySubtractionRule rule = new CompareBySubtractionRule();
        assertThat(RuleTests.lines(rule, ordering("Integer", comparison))).isEmpty();
        assertThat(RuleTests.lines(rule, ordering("Integer", "(a >>> 32) - (b >>> 32)"))).containsExactly(4);
    }

    @Test
    public void usesTheKeyOrValueTypeOfAMapEntryComparator() {
        String code = """
                import java.util.*;
                class Market {
                    public static final Comparator<Map.Entry<Short, Integer>> BY_CODE =
                            Map.Entry.comparingByKey((a, b) -> a - b);
                    public static final Comparator<Map.Entry<Short, Integer>> BY_STOCK =
                            Map.Entry.comparingByValue((a, b) -> a - b);
                }
                """;
        assertThat(RuleTests.lines(new CompareBySubtractionRule(), code)).containsExactly(6);
    }

    @Test
    public void aNegativeDivisorCanMoveATransformedKeyAcrossZero() {
        String difference = "Math.floorMod(a, -Integer.MAX_VALUE) - Math.floorMod(b, Integer.MAX_VALUE)";
        assertThat(RuleTests.lines(new CompareBySubtractionRule(), ordering("Integer", difference))).containsExactly(4);
        assertThat(Math.floorMod(-5, -Integer.MAX_VALUE) - Math.floorMod(Integer.MAX_VALUE - 1, Integer.MAX_VALUE))
                .isPositive();
    }
}
