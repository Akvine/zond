package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.BinarySearchSentinelRule;
import ru.akvine.zond.rules.logical.InclusiveSearchEndRule;
import ru.akvine.zond.rules.logical.SearchMidpointOverflowRule;
import ru.akvine.zond.rules.logical.StalledBinarySearchRule;
import ru.akvine.zond.rules.logical.UncheckedSearchIndexRule;
import ru.akvine.zond.rules.logical.UnsortedBinarySearchRule;
import ru.akvine.zond.services.FindingFilters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class BinarySearchPrecisionTest {
    private static final String HEAD = """
            import java.util.*;
            class Slots {
                public boolean contains(int[] data, int key) {
                    int position = Arrays.binarySearch(data, key);
                    %s
                }
            }
            """;
    private static final String READ = """
            import java.util.*;
            class Delivery {
                public int next(int[] days, int day) {
                    int p = Arrays.binarySearch(days, day);
                    %s
                }
            }
            """;

    @Test
    public void insertionAtTheEndIsNotAnExistingIndex() {
        int[] days = {5, 15, 25};
        int before = Arrays.binarySearch(days, 1);
        int middle = Arrays.binarySearch(days, 6);
        int after = Arrays.binarySearch(days, 40);
        assertThat(before).isEqualTo(-1);
        assertThat(middle).isEqualTo(-2);
        assertThat(~after).isEqualTo(days.length);
        assertThatThrownBy(() -> Arrays.asList(5, 15, 25).get(~after)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"position != -1", "-1 != position", "position > 0", "0 < position"})
    public void distinguishesMembershipFromASpecificRank(String condition) {
        String body = "return " + condition + ";";
        BinarySearchSentinelRule rule = new BinarySearchSentinelRule();
        assertThat(RuleTests.lines(rule, HEAD.formatted(body))).containsExactly(5);
        assertThat(RuleTests.lines(rule, HEAD.formatted(body).replace("contains", "onlySecondHalf"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"p >= 0", "0 <= p", "p > -1", "-1 < p", "p == 0"})
    public void provesTheRightSideOfComparisons(String guard) {
        UncheckedSearchIndexRule rule = new UncheckedSearchIndexRule();
        assertThat(RuleTests.lines(rule, READ.formatted("return " + guard + " ? days[p] : 0;"))).isEmpty();
        assertThat(RuleTests.lines(rule, READ.formatted("return " + guard + " ? 0 : days[p];"))).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"~p", "-p - 1", "-1 - p", "-(p + 1)"})
    public void decodedInsertionPointStillNeedsAnUpperBound(String transform) {
        String conditional = "int index = p < 0 ? " + transform + " : p;";
        String assigned = "if (p < 0) { p = " + transform + "; } int index = p;";
        UncheckedSearchIndexRule rule = new UncheckedSearchIndexRule();
        for (String code : List.of(conditional, assigned)) {
            assertThat(RuleTests.lines(rule, READ.formatted(code + " return days[index];"))).as(code).containsExactly(5);
            String good = code + " if (index >= days.length) { return 0; } return days[index];";
            assertThat(RuleTests.lines(rule, READ.formatted(good))).as(code).isEmpty();
        }
    }

    @Test
    public void doesNotTransferACheckAcrossReassignmentOrToAnotherResult() {
        UncheckedSearchIndexRule rule = new UncheckedSearchIndexRule();
        String mixed = "int other = Arrays.binarySearch(days, day + 1); return p >= 0 ? days[other] : 0;";
        assertThat(RuleTests.lines(rule, READ.formatted(mixed))).containsExactly(5);
        String guarded = "if (p < 0) { return 0; } p = Arrays.binarySearch(days, day + 1); return days[p];";
        assertThat(RuleTests.lines(rule, READ.formatted(guarded))).containsExactly(5);
        assertThat(RuleTests.lines(rule, READ.formatted(guarded.replace("days[p]", "p < 0 ? 0 : days[p]")))).isEmpty();
        String custom = READ.formatted("return days[p];").replace("java.util.*", "shop.Arrays");
        assertThat(RuleTests.lines(rule, custom)).isEmpty();
    }

    @Test
    public void reportKeepsSeparateIndexesOnOneSourceLine(@TempDir Path root) throws IOException {
        String body = "if (p == -1) { return 0; } return days[p] + days[Arrays.binarySearch(days, day + 5)];";
        String code = READ.formatted(body);
        SourceFile source = RuleTests.parse(Files.writeString(root.resolve("Delivery.java"), code), code);
        BinarySearchSentinelRule sentinel = new BinarySearchSentinelRule();
        UncheckedSearchIndexRule index = new UncheckedSearchIndexRule();
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(sentinel, index));
        ScanContext context = new ScanContext(root, List.of(source), List.of(), List.of());
        List<Violation> violations = new ArrayList<>(sentinel.check(source));
        assertThat(filters.select(violations, context).violations()).hasSize(1);
        violations.addAll(index.check(source));
        assertThat(filters.select(violations, context).violations()).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.ruleCode()).isEqualTo(index.code()));
    }

    @Test
    public void checksOrderingOnlyInsideTheSearchedSliceWithItsComparator() {
        UnsortedBinarySearchRule rule = new UnsortedBinarySearchRule();
        String array = """
                import java.util.*;
                class Catalog {
                    public int slot(int key) {
                        int[] values = {8, 1, 5, 7, 0};
                        return Arrays.binarySearch(values, 1, 4, key);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, array)).isEmpty();
        String broken = array.replace("1, 5", "5, 1");
        assertThat(RuleTests.lines(rule, broken)).containsExactly(5);
        assertThat(RuleTests.lines(rule, broken.replace("return Arrays", "Arrays.sort(values, 1, 4); return Arrays")))
                .isEmpty();
        String list = """
                import static java.util.Collections.binarySearch;
                import java.util.*;
                class Catalog {
                    public int slot(String key) {
                        List<String> data = List.of("west", "east");
                        return binarySearch(data, key, Comparator.reverseOrder());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, list)).isEmpty();
        assertThat(RuleTests.lines(rule, list.replace("reverseOrder", "naturalOrder"))).containsExactly(6);
    }

    private static final String LOOP = """
            class Index {
                public int find(int[] data, int low, int high) {
                    while (low < high) {
                        int mid = low + (high - low) / 2;
                        if (data[mid] < 0) { low = mid + 1; } else { high = mid; }
                    }
                    return low;
                }
            }
            """;

    @Test
    public void distinguishesRoundingDirectionAndSignedOverflow() {
        int low = Integer.MAX_VALUE - 4;
        int high = Integer.MAX_VALUE;
        assertThat((low + high) / 2).isNegative();
        assertThat((low + high) >>> 1).isEqualTo(low + (high - low) / 2);
        String bad = LOOP.replace("low + (high - low) / 2", "(low + high) >> 1");
        SearchMidpointOverflowRule overflow = new SearchMidpointOverflowRule();
        assertThat(RuleTests.lines(overflow, bad)).containsExactly(4);
        assertThat(RuleTests.lines(overflow, bad.replace(">>", ">>>"))).isEmpty();
        assertThat(RuleTests.lines(overflow, LOOP)).isEmpty();

        StalledBinarySearchRule progress = new StalledBinarySearchRule();
        assertThat(RuleTests.lines(progress, LOOP)).isEmpty();
        assertThat(RuleTests.lines(progress, LOOP.replace("mid + 1", "mid"))).containsExactly(5);
        String ceiling = LOOP.replace("high - low", "high - low + 1").replace("mid + 1", "mid");
        assertThat(RuleTests.lines(progress, ceiling)).containsExactly(5);
        assertThat(RuleTests.lines(progress, ceiling.replace("high = mid;", "high = mid - 1;"))).isEmpty();
    }

    @Test
    public void validatesRecursiveArgumentsOnlyWhenTheSameProblemCanRepeat() {
        String code = """
                class Threshold {
                    public int next(int key, int left, int right) {
                        if (left >= right) { return left; }
                        int pivot = (left + right) / 2;
                        if (pivot < key) { return next(key, pivot, right); }
                        return next(key, left, pivot);
                    }
                }
                """;
        assertThat(RuleTests.lines(new StalledBinarySearchRule(), code)).containsExactly(5);
        assertThat(RuleTests.lines(new SearchMidpointOverflowRule(), code)).containsExactly(4);
        String fixed = code.replace("pivot, right", "pivot + 1, right")
                .replace("(left + right) / 2", "left + (right - left) / 2");
        assertThat(RuleTests.lines(new StalledBinarySearchRule(), fixed)).isEmpty();
        assertThat(RuleTests.lines(new SearchMidpointOverflowRule(), fixed)).isEmpty();
    }

    @Test
    public void inclusiveUpperBoundMustStillReferToTheSameArray() {
        String code = LOOP.replace("int low, int high", "int low")
                .replace("while (low < high)", "int high = data.length; while (low <= high)")
                .replace("high = mid;", "high = mid - 1;");
        InclusiveSearchEndRule rule = new InclusiveSearchEndRule();
        assertThat(RuleTests.lines(rule, code)).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("while", "high--; while"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("data.length", "data.length - 1"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("int low)", "int low, int[] other)").replace("data[mid]", "other[mid]")))
                .isEmpty();
    }
}
