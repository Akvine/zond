package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DuplicateFactoryKeyRule;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DuplicateFactoryKeyPrecisionTest {
    private final DuplicateFactoryKeyRule rule = new DuplicateFactoryKeyRule();

    @Test
    public void verifiesTheOverloadsAndBoxingOnTheJdk() {
        String[] names = {"x", "x"};
        assertThatThrownBy(() -> Set.of(names)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Set.<String[]>of(names)).hasSize(1);
        assertThat(Set.of(new int[]{2, 2})).hasSize(1);
        assertThat(Set.of((Object) 1, (byte) 1, (short) 1, 1L, 1.0, 1F, (char) 1)).hasSize(7);
        assertThat(Map.of(-0.0, "a", 0.0, "a")).hasSize(2);
        assertThatThrownBy(() -> Map.of(Double.NaN, 1, 0D / 0D, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Map.ofEntries(Map.entry(1, "a"), Map.entry(1, "b")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    public record Keys(String left, String same, String different) {
    }

    public static Stream<Keys> keys() {
        return Stream.of(
                new Keys("1L", "1L << 0", "1"),
                new Keys("0xffff_ffff", "-1", "0xffff_ffffL"),
                new Keys("1.0F", "1F", "1.0"),
                new Keys("0D", "0.0", "-0.0"),
                new Keys("Double.NaN", "0D / 0D", "Float.NaN"),
                new Keys("'A'", "(char) 65", "65"),
                new Keys("Byte.MAX_VALUE", "(byte) 127", "127"),
                new Keys("(short) 1", "s", "(byte) 1"),
                new Keys("boxed", "(byte) 1", "1"),
                new Keys("asObject", "(byte) 1", "1"),
                new Keys("true ? b : 4", "(byte) 1", "1"),
                new Keys("true ? 1 : s", "(short) 1", "1"),
                new Keys("true ? 1 : 2L", "1L", "1"),
                new Keys("one", "one", "other"),
                new Keys("Flag.ONE", "flag", "Other.ONE"),
                new Keys("Integer.TYPE", "int.class", "Integer.class"),
                new Keys("String.class", "java.lang.String.class", "String[].class"),
                new Keys("Boolean.TRUE", "Boolean.valueOf(true)", "false"),
                new Keys("array", "array", "new int[]{1}"),
                new Keys("new String(\"x\")", "\"x\"", "\"X\""),
                new Keys("\"joined\"", "\"join\" + \"ed\"", "\"join\""));
    }

    @ParameterizedTest
    @MethodSource("keys")
    public void usesObjectEqualityForEachFactory(Keys keys) {
        String program = """
                import java.util.*;
                class Factory {
                    public enum Flag { ONE }
                    public enum Other { ONE }
                    public void build(String one, String other) {
                        Flag flag = Flag.ONE;
                        byte b = 1;
                        short s = 1;
                        Byte boxed = 1;
                        Object asObject = (byte) 1;
                        int[] array = {1};
                        Set.of(LEFT, "middle", SAME);
                        Set.of(LEFT, "middle", DIFFERENT);
                        Map.of(LEFT, 1, SAME, 2);
                        Map.of(LEFT, 1, DIFFERENT, 1);
                        Map.ofEntries(Map.entry(LEFT, 1), Map.entry(SAME, 2));
                        Map.ofEntries(Map.entry(LEFT, 1), Map.entry(DIFFERENT, 1));
                    }
                }
                """.replace("LEFT", keys.left()).replace("SAME", keys.same()).replace("DIFFERENT", keys.different());
        assertThat(RuleTests.lines(rule, program)).containsExactly(12, 14, 16);
    }

    @Test
    public void recognizesOnlyJdkFactoriesAndSkipsNullAndUnreachablePaths() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import static java.util.Map.entry;
                import static java.util.Map.ofEntries;
                import static java.util.Set.of;
                class Check {
                    public static class Map {
                        public static int of(int a, int b, int c, int d) { return a + b + c + d; }
                    }
                    public void check() {
                        of(1, 1);
                        ofEntries(entry(1, true), entry(1, false));
                        Map.of(1, 2, 1, 3);
                        java.util.Map.of(1, 2, 1, 3);
                        java.util.Map.of(1, null, 1, 2);
                        Set.of((String) null, "q", "q");
                        if (false) { Set.of(1, 1); }
                        List.of(1, 1);
                        Set.copyOf(List.of(1, 1));
                    }
                }
                """)).containsExactly(10, 11, 13);
    }

    @Test
    public void distinguishesArrayContentsFromIndividualArrayArguments() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                class Check {
                    public void check() {
                        String[] names = {"x", "x"};
                        Set.of(names);
                        Set.<String[]>of(new String[]{"x", "x"});
                        Set.of((Object) new String[]{"x", "x"});
                        Set.of(new int[]{1, 1});
                        Set.of(new Integer[]{1, 1});
                        Map.ofEntries(new Map.Entry[]{Map.entry("id",1), Map.entry("id",2)});
                        String[] changed = {"q", "q"};
                        changed[0] = "fixed";
                        Set.of(changed);
                    }
                }
                """)).containsExactly(5, 9, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Map.of(\"privateMarker\", 1, \"privateMarker\", 2)",
            "Set.of(\"privateMarker\", \"privateMarker\", \"privateMarker\")"})
    public void reportsOnlyPositionsAndDoesNotEchoTheKey(String call) {
        List<Violation> findings = RuleTests.check(rule, "import java.util.*; class Check { Object table = " + call + "; }");
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("IllegalArgumentException", "1").doesNotContain("privateMarker");
            assertThat(finding.confidence()).isEqualTo(Confidence.CONFIRMED);
        });
    }

    @Test
    public void replaysOnlyTheIndexWritesGuaranteedBeforeTheCall() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                class Check {
                    public void check(boolean flag) {
                        String[] first = {"a", "b"};
                        String[] copy = first;
                        copy[1] = first[0];
                        Set.of(first);
                        String[] second = {"a", "a"};
                        String[] alias = second;
                        second[0] = "fixed";
                        Set.of(alias);
                        Integer[] filled = new Integer[3];
                        Arrays.fill(filled, 7);
                        Set.of(filled);
                        String[] shifted = {"1", "2", "3"};
                        System.arraycopy(shifted, 0, shifted, 1, 2);
                        Set.of(shifted);
                        String[] maybe = {"1", "1"};
                        if (flag) { maybe[1] = "3"; }
                        Set.of(maybe);
                        String[] unknown = {"1", "1"};
                        change(unknown);
                        Set.of(unknown);
                        String[] repeated = {"1", "1"};
                        for (int i = 0; i < repeated.length; i++) { repeated[i] = String.valueOf(i); }
                        Set.of(repeated);
                    }
                    public void change(String[] input) { input[1] = "3"; }
                }
                """)).containsExactly(7, 14, 17);
    }
}
