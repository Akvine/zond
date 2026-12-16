package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.PureCallResultIgnoredRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RecursiveResultAccuracyTest {
    @Test
    public void detectsADroppedRecursiveResultInOneBranch() {
        String code = """
                class Tree {
                    private int count(Tree node) {
                        if (node == null) { return 0; }
                        count(node.left);
                        return 1 + count(node.right);
                    }
                    private Tree left, right;
                }
                """;
        assertThat(lines(code)).containsExactly(4);
        assertThat(lines(code.replace("count(node.left);", "int total = count(node.left);")
                .replace("return 1 +", "return 1 + total +"))).isEmpty();
    }

    @Test
    public void keepsSideEffectsAndExplicitFailures() {
        String code = """
                class Tree {
                    private int count(Tree node) {
                        if (node == null) { return 0; }
                        this.visits++;
                        count(node.left);
                        return 1 + count(node.right);
                    }
                    private Tree left, right;
                    private int visits;
                }
                """;
        assertThat(lines(code)).isEmpty();
        assertThat(lines(code.replace("this.visits++;", "audit(node);"))).isEmpty();
        assertThat(lines(code.replace("this.visits++;", "if (visits > 10) { throw new IllegalStateException(); }")))
                .isEmpty();
    }

    @Test
    public void doesNotInferPurityForOverridableOrMutuallyRecursiveMethods() {
        String code = """
                class Walker {
                    public int read(int depth) {
                        if (depth <= 0) { return 0; }
                        read(depth - 1);
                        return read(depth - 2);
                    }
                    private int step(int n) { return n == 0 ? 0 : next(n - 1); }
                    private int next(int n) { step(n); return step(n - 1); }
                }
                """;
        assertThat(lines(code)).isEmpty();
    }

    @Test
    public void checksBodiesOfAnonymousComparatorsAndRejectsEscapingLists() {
        String code = """
                import java.util.ArrayList;
                import java.util.Comparator;
                class Search {
                    private final ArrayList<Comparator<Search>> order = new ArrayList<>();
                    private int key;
                    public Search() {
                        order.add(new Comparator<Search>() {
                            public int compare(Search a, Search b) { return Integer.compare(a.key, b.key); }
                        });
                    }
                    private Search left, right;
                    private Search choose(Search node, Search other) {
                        if (node == null) { return other; }
                        if (order.get(0).compare(node, other) < 0) {
                            choose(node.left, other);
                        }
                        return choose(node.right, other);
                    }
                }
                """;
        assertThat(lines(code)).containsExactly(15);
        assertThat(lines(code.replace("choose(node.left, other);", "other = choose(node.left, other);"))).isEmpty();
        assertThat(lines(code.replace("Integer.compare(a.key, b.key)", "Integer.compare(a.key++, b.key)"))).isEmpty();
        assertThat(lines(code.replace("public Search() {", "public Search() { publish(order);"))).isEmpty();
        assertThat(lines(code.replace("private int key;", "public Object list(Search s) { return s.order; } private int key;")))
                .isEmpty();
    }

    @Test
    public void distinguishesAFieldWriteFromALocalOfTheSameNameInAnotherBlock() {
        String code = """
                class Walker {
                    private int count;
                    private int visit(int depth) {
                        if (depth <= 0) { int count = 0; return count; }
                        count++;
                        visit(depth - 1);
                        return visit(depth - 2);
                    }
                }
                """;
        assertThat(lines(code)).isEmpty();
        assertThat(lines(code.replace("count++;", "count = depth;"))).isEmpty();
        String inherited = code.replace("class Walker {", "class Base { protected int count; } class Walker extends Base {")
                .replace("private int count;", "");
        assertThat(lines(inherited)).isEmpty();
        assertThat(lines(code.replace("count++;", "depth--;"))).containsExactly(6);
    }

    @Test
    public void observesArrayWritesAfterSwitchingToAnExternalReference() {
        String code = """
                class Walker {
                    private int visit(int depth, int[] external) {
                        if (depth <= 0) { return 0; }
                        int[] scratch = new int[1];
                        scratch = external;
                        scratch[0]++;
                        visit(depth - 1, external);
                        return scratch[0] + visit(depth - 2, external);
                    }
                }
                """;
        assertThat(lines(code)).isEmpty();
        assertThat(lines(code.replace("scratch = external;", ""))).containsExactly(7);
    }

    @Test
    public void distinguishesReassignedFromLocalBuilders() {
        String code = """
                class Walker {
                    private int visit(int depth, StringBuilder output) {
                        if (depth <= 0) { return 0; }
                        StringBuilder builder = new StringBuilder();
                        builder = output;
                        builder.append(depth);
                        visit(depth - 1, output);
                        return builder.length() + visit(depth - 2, output);
                    }
                }
                """;
        assertThat(lines(code)).isEmpty();
        assertThat(lines(code.replace("builder = output;", ""))).containsExactly(7);
    }

    public List<Integer> lines(String source) {
        return RuleTests.checkProject(new PureCallResultIgnoredRule(), Map.of("Example.java", source))
                .stream().map(Violation::line).toList();
    }
}
