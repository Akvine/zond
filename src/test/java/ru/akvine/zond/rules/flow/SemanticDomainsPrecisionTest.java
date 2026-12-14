package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Nodes;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

public class SemanticDomainsPrecisionTest {
    @TempDir
    public Path root;

    public List<String> methods(String source, FlowAnalysis.Kind... kinds) throws IOException {
        Files.writeString(root.resolve("Cases.java"), source);
        List<SourceFile> sources = new FileSystemSourceLoader().load(root, p -> true, List.of(), 1).sources();
        SmtOptions disabled = new SmtOptions(false, 1, 0, false, false, false);
        return FlowAnalysis.of(sources, disabled).findings(Set.of(kinds)).stream()
                .map(error -> Nodes.enclosingCallable(error.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString())
                .toList();
    }

    @Test
    public void equalitiesCancelSharedTermsOnlyInTheSameJavaArithmetic() throws IOException {
        String source = """
                public class Cases {
                    public int same(int x, int y, int z) {
                        if (x + y == y + z) {
                            return 10 / (x - z);
                        }
                        return 1;
                    }
                    public long transitive(long a, long b, long c, long d) {
                        if (a - d == b - d && b + d == d + c) {
                            return 10 / (a - c);
                        }
                        return 1;
                    }
                    public int doubled(int x, int y) {
                        if (2 * x == 2 * y) {
                            return 10 / (x - y);
                        }
                        return 1;
                    }
                    public long promotion(int x, int y, long z) {
                        if (x + y == y + z) {
                            return 10 / (x - z);
                        }
                        return 1;
                    }
                    public int changed(int x, int y, int z) {
                        if (x + y == z + y) {
                            x++;
                            return 10 / (x - z);
                        }
                        return 1;
                    }
                }
                """;
        assertThat(methods(source, DIVISION_BY_ZERO)).containsExactlyInAnyOrder("same", "transitive");
    }

    @Test
    public void mergedArmsKeepProductsAndUseComparisonsToSelectOtherValues() throws IOException {
        String source = """
                public class Cases {
                    public int product(boolean flag) {
                        int x, y;
                        if (flag) { x = 1; y = 6; } else { x = 2; y = 3; }
                        return 10 / (x * y - 6);
                    }
                    public int guard(boolean flag) {
                        int x, y, d;
                        if (flag) { x = 5; y = 1; d = 0; } else { x = 3; y = 3; d = 1; }
                        if (x > y) {
                            return 10 / d;
                        }
                        return 0;
                    }
                    public int independent(boolean flag, int other) {
                        int x, y;
                        if (flag) { x = 1; y = 6; } else { x = 2; y = 3; }
                        x = other;
                        return 10 / (x * y - 6);
                    }
                    public int sometimes(boolean flag) {
                        int x, y;
                        if (flag) { x = 1; y = 6; } else { x = 2; y = 4; }
                        return 10 / (x * y - 6);
                    }
                }
                """;
        assertThat(methods(source, DIVISION_BY_ZERO)).containsExactlyInAnyOrder("product", "guard");
    }

    @Test
    public void listCopiesBulkWritesAndInsertionRespectOrderAndAliasing() throws IOException {
        String source = """
                import java.util.*;
                public class Cases {
                    public int inserted() {
                        List<Integer> original = new ArrayList<>(List.of(8, 2));
                        List<Integer> copy = new ArrayList<>(original);
                        copy.add(1, 0);
                        return 1 / copy.get(1);
                    }
                    public int preserved() {
                        List<Integer> original = new ArrayList<>(List.of(8, 2));
                        List<Integer> copy = new ArrayList<>(original);
                        copy.add(1, 0);
                        return 1 / original.get(1);
                    }
                    public int appended() {
                        List<Integer> items = new ArrayList<>(List.of(5));
                        List<Integer> alias = items;
                        alias.addAll(List.of(7, 0));
                        return 10 / items.get(2);
                    }
                    public int uncertain(List<Integer> input) {
                        List<Integer> items = new ArrayList<>(List.of(5));
                        items.addAll(input);
                        return 10 / items.get(2);
                    }
                }
                """;
        assertThat(methods(source, DIVISION_BY_ZERO)).containsExactlyInAnyOrder("inserted", "appended");
        assertThat(methods(source, INDEX_OUT_OF_BOUNDS)).isEmpty();
    }

    @Test
    public void nestedMutationsUseTheContentsAfterArgumentsHaveRun() throws IOException {
        String source = """
                import java.util.*;
                public class Cases {
                    public int rotated() {
                        List<Integer> values = new ArrayList<>(List.of(8, 0));
                        values.add(values.remove(0));
                        return 1 / values.get(0);
                    }
                    public int safe() {
                        List<Integer> values = new ArrayList<>(List.of(0, 8));
                        List<Integer> alias = values;
                        values.add(alias.remove(0));
                        return 1 / values.get(0);
                    }
                    public int moved() {
                        List<Integer> values = new ArrayList<>(List.of(1));
                        List<Integer> other = new ArrayList<>(List.of(0, 8));
                        values.add((values = other).get(0));
                        return 1 / (other.size() - 3);
                    }
                }
                """;
        assertThat(methods(source, DIVISION_BY_ZERO)).containsExactly("rotated");
    }

    @Test
    public void mapsDistinguishMissingKeysNullValuesAndReplacements() throws IOException {
        String source = """
                import java.util.*;
                public class Cases {
                    public int overwritten() {
                        Map<String, Integer> items = new HashMap<>(Map.of("x", 5));
                        items.putAll(Map.of("x", 0, "y", 1));
                        items.putIfAbsent("x", 2);
                        return 10 / items.get("x");
                    }
                    public int missing() {
                        Map<String, Integer> items = new HashMap<>();
                        items.replace("x", 1);
                        return 10 / items.getOrDefault("x", 0);
                    }
                    public int present() {
                        Map<String, Integer> items = new HashMap<>();
                        items.put("x", null);
                        items.putIfAbsent("x", 0);
                        items.replace("x", 1);
                        return 10 / items.get("x");
                    }
                    public int unknown(String key) {
                        Map<String, Integer> items = new HashMap<>(Map.of("x", 0));
                        items.replace(key, 1);
                        return 10 / items.get("x");
                    }
                }
                """;
        assertThat(methods(source, DIVISION_BY_ZERO)).containsExactlyInAnyOrder("overwritten", "missing");
    }

    @Test
    public void setsRetainOnlySharedKeysAndDoNotCountDuplicates() throws IOException {
        String source = """
                import java.util.*;
                public class Cases {
                    public int duplicate() {
                        Set<String> names = new HashSet<>(Set.of("x"));
                        names.addAll(Set.of("x", "y"));
                        return 10 / (names.size() - 2);
                    }
                    public int fromList() {
                        Set<String> names = new HashSet<>(List.of("x", "x", "y"));
                        names.retainAll(List.of("y", "y"));
                        return 10 / (names.size() - 1);
                    }
                    public int emptied() {
                        Set<String> names = new HashSet<>(Set.of("x", "y"));
                        Set<String> copy = names;
                        copy.retainAll(Set.of("x", "other"));
                        names.removeAll(Set.of("x"));
                        return 10 / names.size();
                    }
                    public int remains() {
                        Set<String> names = new HashSet<>(Set.of("x", "y"));
                        names.removeAll(Set.of("x"));
                        return 10 / names.size();
                    }
                }
                """;
        assertThat(methods(source, DIVISION_BY_ZERO)).containsExactlyInAnyOrder("duplicate", "emptied", "fromList");
    }

    @Test
    public void methodSummaryPreservesTheOldCellForWeakStores() throws IOException {
        String source = """
                public class Cases {
                    public static class Box { public String field; }
                    public static void wipe(Box box) { box.field = null; }
                    public int weak(boolean flag) {
                        Box a = new Box(), b = new Box();
                        a.field = "a"; b.field = "b";
                        Box chosen = flag ? a : b;
                        wipe(chosen);
                        return a.field.length();
                    }
                    public int strong(boolean flag) {
                        Box a = new Box(), b = new Box();
                        a.field = "a"; b.field = "b";
                        Box chosen = flag ? a : b;
                        if (chosen == b) {
                            wipe(chosen);
                            return a.field.length() + b.field.length();
                        }
                        return 1;
                    }
                }
                """;
        assertThat(methods(source, NULL_DEREFERENCE)).containsExactly("strong");
        assertThat(methods(source, POSSIBLE_NULL_DEREFERENCE)).containsExactly("weak");
    }

    @Test
    public void referenceTestsRecoverStrongStoresWithoutChangingOtherTargets() throws IOException {
        String source = """
                public class Cases {
                    public static class Box { public String field; }
                    public int equalsTarget(boolean flag) {
                        Box a = new Box(), b = new Box();
                        a.field = "a"; b.field = "b";
                        Box chosen = flag ? a : b;
                        if (chosen == a) {
                            chosen.field = null;
                            return b.field.length() + a.field.length();
                        }
                        return 0;
                    }
                    public int excludesTarget(boolean flag) {
                        Box a = new Box(), b = new Box();
                        a.field = "a"; b.field = "b";
                        Box chosen = flag ? a : b;
                        if (a != chosen) {
                            chosen.field = null;
                            return a.field.length() + b.field.length();
                        }
                        return 0;
                    }
                    public int uncertain(boolean flag) {
                        Box a = new Box(), b = new Box();
                        a.field = "a"; b.field = "b";
                        Box chosen = flag ? a : b;
                        chosen.field = null;
                        return a.field.length();
                    }
                }
                """;
        assertThat(methods(source, NULL_DEREFERENCE)).containsExactlyInAnyOrder("equalsTarget", "excludesTarget");
        assertThat(methods(source, POSSIBLE_NULL_DEREFERENCE)).containsExactly("uncertain");
    }
}
