package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.BufferPrependInLoopRule;
import ru.akvine.zond.rules.performance.RepeatedGrowthCopyRule;

import static org.assertj.core.api.Assertions.assertThat;

public class GrowingAccumulatorRulesTest {
    private final RepeatedGrowthCopyRule copy = new RepeatedGrowthCopyRule();
    private final BufferPrependInLoopRule prepend = new BufferPrependInLoopRule();

    @Test
    public void detectsFixedGrowthAndConcatenationOfIncomingBlocks() {
        assertThat(RuleTests.lines(copy, """
                import java.util.Arrays;
                import static java.util.Arrays.copyOfRange;
                class Sample {
                    private byte[] data = new byte[0];
                    public void read(byte[][] blocks, int[] offsets, String[] tags) {
                        final int step = 2;
                        for (byte[] block : blocks) {
                            this.data = Arrays.copyOf(data, this.data.length + block.length);
                            offsets = copyOfRange(offsets, 0, step + (offsets.length));
                            tags = java.util.Arrays.copyOf(tags, tags.length + 1, String[].class);
                        }
                    }
                }
                """)).containsExactly(8, 9, 10);
    }

    @Test
    public void ignoresGeometricCapacityChangesWindowsOneOffCopiesAndDifferentSources() {
        assertThat(RuleTests.lines(copy, """
                import java.util.Arrays;
                class Sample {
                    public void process(int[] a, int[] b, int[] c, int[] d, int[] e, int[] f, int[] input) {
                        for (int item : input) {
                            a = Arrays.copyOf(a, a.length + a.length);
                            b = Arrays.copyOf(b, b.length * 2);
                            c = Arrays.copyOf(c, c.length + (c.length >> 1));
                            d = Arrays.copyOfRange(d, 1, d.length + 1);
                            e = Arrays.copyOf(e, e.length + 0);
                            f = Arrays.copyOf(a, f.length + 1);
                            int[] scratch = new int[1];
                            scratch = Arrays.copyOf(scratch, scratch.length + 1);
                            if (item < 0) {
                                input = Arrays.copyOf(input, input.length + 1);
                                break;
                            }
                        }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void requiresAReassignedGrowingCollectionAndKeepsSnapshotsIndependent() {
        assertThat(RuleTests.lines(copy, """
                import java.util.*;
                class Sample {
                    public void process(List<String> items, List<String> all, Deque<String> queue,
                                        List<String> page, List<String> unchanged) {
                        for (String item : items) {
                            all = new ArrayList<>(all);
                            all.add(item);
                            queue.offer(item);
                            queue = new java.util.ArrayDeque<>(queue);
                            List<String> snapshot = new ArrayList<>(all);
                            unchanged = new ArrayList<>(unchanged);
                            page = new LinkedList<>(page);
                            page.add(item);
                            page.clear();
                        }
                    }
                }
                """)).containsExactly(6, 9);
    }

    @Test
    public void detectsBothJdkBuffersInLoopsAndIteratingLambdas() {
        assertThat(RuleTests.lines(prepend, """
                import java.util.List;
                class Sample {
                    private final StringBuffer text = new StringBuffer();
                    public void process(List<String> words) {
                        final int first = 0;
                        StringBuilder output = new StringBuilder();
                        words.forEach(word -> output.insert(first, word).insert(0, ' '));
                        for (String word : words) {
                            this.text.append('!').insert(0, word, 0, word.length());
                        }
                    }
                }
                """)).containsExactly(7, 9);
    }

    @Test
    public void ignoresEmptyNonFrontAndTruncatedInserts() {
        assertThat(RuleTests.lines(prepend, """
                import java.util.List;
                class Sample {
                    public void process(List<String> words, StringBuilder text, StringBuilder page,
                                        StringBuffer fixed, StringBuilder temporary) {
                        for (String word : words) {
                            text.insert(text.length(), word);
                            text.insert(0, "");
                            text.insert(0, word, 1, 1);
                            text.insert(0, word.toCharArray(), 1, 0);
                            page.setLength(0);
                            page.insert(0, word);
                            fixed.insert(0, '!');
                            fixed.deleteCharAt(fixed.length() - 1);
                            temporary = new StringBuilder();
                            temporary.insert(0, word);
                            StringBuilder local = new StringBuilder();
                            local.insert(0, word);
                        }
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void excludesSmallLoopsSizeGuardsAndResetsOfTheSameValue() {
        String source = """
                import java.util.*;
                class Sample {
                    public void process(List<String> words, StringBuilder small, StringBuilder limited,
                                        byte[] data, byte[] block, byte[] result) {
                        for (int i = 0; i < 5; i++) {
                            data = Arrays.copyOf(data, data.length + 1);
                        }
                        List.of("x", "y").forEach(s -> small.insert(0, s));
                        for (String word : words) {
                            if (limited.length() < 10) {
                                limited.insert(0, word);
                            }
                            if (block.length < 20) {
                                block = Arrays.copyOf(block, block.length + 1);
                            }
                            result = Arrays.copyOf(result, result.length + 1);
                            result = new byte[0];
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(copy, source)).isEmpty();
        assertThat(RuleTests.lines(prepend, source)).isEmpty();
    }

    @Test
    public void distinguishesShadowingFieldsAndLocalVariablesByDeclaration() {
        assertThat(RuleTests.lines(prepend, """
                class Sample {
                    private final StringBuilder output = new StringBuilder();
                    public void process(String[] words, StringBuilder output) {
                        for (String word : words) {
                            output.setLength(0);
                            this.output.insert(0, word);
                        }
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    public void lowerBoundsAndUnrelatedSizeChecksDoNotLimitGrowth() {
        assertThat(RuleTests.lines(prepend, """
                class Sample {
                    public int count(String input, StringBuilder digits, StringBuilder prefix) {
                        int zeroes = 0;
                        for (int i = input.length() - 1; i >= 0; i--) {
                            char c = input.charAt(i);
                            digits.insert(0, c);
                            if (digits.length() > 1 && c == '0') {
                                zeroes++;
                            }
                            if (0 < prefix.length()) {
                                prefix.insert(0, c);
                            }
                        }
                        return zeroes;
                    }
                }
                """)).containsExactly(6, 11);
    }

    @Test
    public void skipsEmptyGrowthDoublingTruncationAndGuardedAdditions() {
        String source = """
                import java.util.*;
                class Sample {
                    public void process(String[] input, List<String> all, List<String> limited,
                                        List<String> same, StringBuilder text, StringBuilder page,
                                        StringBuilder once, StringBuilder bounded) {
                        for (String word : input) {
                            all = new ArrayList<>(all);
                            all.addAll(List.of());
                            limited = new ArrayList<>(limited);
                            if (5 > limited.size()) {
                                limited.add(word);
                            }
                            same.addAll(same);
                            same = new ArrayList<>(same);
                            text.insert(0, text.toString());
                            page.insert(0, word).setLength(0);
                            if (once.isEmpty()) {
                                once.insert(0, word);
                            }
                            if (bounded.length() >= 10) {
                                continue;
                            }
                            bounded.insert(0, word);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(copy, source)).isEmpty();
        assertThat(RuleTests.lines(prepend, source)).isEmpty();
    }

    @Test
    public void ignoresApplicationApisWithJdkNames() {
        String source = """
                class Arrays {
                    public static int[] copyOf(int[] values, int n) { return values; }
                }
                class StringBuilder {
                    public void insert(int i, String s) {}
                }
                class ArrayList<E> {
                    public ArrayList(ArrayList<E> other) {}
                    public void add(E item) {}
                }
                class Sample {
                    public void process(StringBuilder out, String[] words, int[] data, ArrayList<String> values) {
                        for (String word : words) {
                            out.insert(0, word);
                            data = Arrays.copyOf(data, data.length + 1);
                            values = new ArrayList<>(values);
                            values.add(word);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(copy, source)).isEmpty();
        assertThat(RuleTests.lines(prepend, source)).isEmpty();
    }
}
