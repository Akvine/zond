package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.MutableMapKeyRule;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MutableKeyPrecisionTest {
    public record Slice(List<String> labels) {
    }

    private static final String POINT = """
            @Data class Point {
                int id;
                @EqualsAndHashCode.Exclude String label;
            }
            """;

    @Test
    public void hashMapLosesLookupAfterItsListKeyChanges() {
        Map<List<String>, Integer> counts = new HashMap<>();
        List<String> key = new ArrayList<>(List.of("apples"));
        counts.put(key, 1);
        key.add("pears");
        assertThat(counts.get(key)).isNull();
        assertThat(counts).hasSize(1);
        assertThat(issues("Map<List<String>, Integer> map, List<String> key",
                "map.put(key, 1); key.add(\"pears\");")).isOne();
    }

    @Test
    public void stampedObjectsAndCollectionsAreFoundThroughStableAliases() {
        assertThat(issues("Map<List<String>, Integer> map, List<String> key",
                "List<String> same = key; map.put(key, 1); same.set(0, \"pears\");")).isOne();
        assertThat(issues("Set<Map<String, Integer>> seen, Map<String, Integer> row",
                "seen.add(row); row.put(\"cents\", 44);")).isOne();
        assertThat(issues("Map<Point, String> map, Point p",
                "Point alias = p; map.putIfAbsent(alias, \"a\"); p.setId(9);")).isOne();
        assertThat(issues("Set<Point> seen, Point p", "seen.add(p); p.id = 7;")).isOne();
        assertThat(issues("Map<Date, String> map, Date time", "map.put(time, \"x\"); time.setTime(5L);")).isOne();
    }

    @Test
    public void removalHasToAffectThisContainerAndKeyOnEveryRelevantPath() {
        String parameters = "Map<Point, String> map, Map<Point, String> other, Point p, Point q, boolean flag";
        String start = "map.put(p, \"a\"); ";
        String end = " p.setId(8);";
        for (String action : List.of("map.remove(p);", "map.clear();", "p = q;",
                "Map<Point, String> names = map; names.remove(p);")) {
            assertThat(issues(parameters, start + action + end)).as(action).isZero();
        }
        for (String action : List.of("other.clear();", "map.remove(q);", "if (flag) { map.clear(); }",
                "map.remove(p, \"b\");", "if (flag) { p = q; }", "map.clear(); map.put(p, \"b\");")) {
            assertThat(issues(parameters, start + action + end)).as(action).isOne();
        }
    }

    @Test
    public void recognizesRealHashInputsOnly() {
        String parameters = "Set<Point> seen, Point p";
        assertThat(issues(parameters, "seen.add(p); p.setLabel(\"moved\");")).isZero();
        assertThat(issues(parameters, "seen.add(p); p.setId(8);")).isOne();
        assertThat(issues(parameters, "seen.add(p); p.id++;")).isOne();
        String hash = "class Key { int value; int other; public int hashCode() { return Integer.hashCode(value); } } ";
        assertThat(issues(hash, "Set<Key> seen, Key key", "seen.add(key); key.setOther(3);")).isZero();
        assertThat(issues(hash, "Set<Key> seen, Key key", "seen.add(key); key.setValue(3);")).isOne();
        assertThat(issues(hash.replace("Integer.hashCode(value)", "17"),
                "Set<Key> seen, Key key", "seen.add(key); key.setValue(3);")).isZero();
    }

    @Test
    public void snapshotsIdentityMapsAndOtherBranchesAreSafe() {
        assertThat(issues("Map<List<Integer>, String> map, List<Integer> key",
                "map.put(List.copyOf(key), \"x\"); key.add(7);")).isZero();
        assertThat(issues("Map<Point, String> map, Point p, boolean first",
                "if (first) { map.put(p, \"x\"); } else { p.setId(8); }")).isZero();
        assertThat(issues("List<String> key",
                "Map<List<String>, Integer> map = new IdentityHashMap<>(); map.put(key, 2); key.clear();")).isZero();
        assertThat(issues("Point p", "Set<Point> seen = new HashSet<>(); seen.add(p); Runnable later = () -> p.setId(7);")).isZero();
        assertThat(issues("class List { public void add(int v) {} }",
                "Map<List, Integer> map, List key", "map.put(key, 1); key.add(7);")).isZero();
    }

    @Test
    public void repeatedSyntaxAtDifferentLocationsMustNotCollapse() {
        assertThat(issues("Map<Point, String> map, Point p, boolean flag",
                "map.put(p, \"x\"); if (flag) { p.setId(3); } else { p.setId(3); }")).isEqualTo(2);
    }

    @Test
    public void recordComponentsCanMutateWhileARecordIsInTheMap() {
        List<String> labels = new ArrayList<>();
        Slice slice = new Slice(labels);
        Map<Slice, Integer> map = new HashMap<>();
        map.put(slice, 1);
        slice.labels().add("pending");
        assertThat(map.get(slice)).isNull();

        String model = "record Slice(List<String> labels) {}";
        String inputs = "Map<Slice, Integer> map, List<String> labels";
        String insert = "Slice slice = new Slice(labels); map.put(slice, 1); ";
        assertThat(issues(model, inputs, insert + "slice.labels().add(\"p\");")).isOne();
        assertThat(issues(model, inputs, insert + "labels.add(\"p\");")).isOne();
        assertThat(issues(model, inputs, insert + "map.clear(); slice.labels().add(\"p\");")).isZero();
        assertThat(issues(model, inputs, insert.replace("Slice(labels)", "Slice(List.copyOf(labels))")
                + "labels.add(\"p\");")).isZero();
        String safe = "record Slice(List<String> labels) { public Slice { labels = List.copyOf(labels); } }";
        assertThat(issues(safe, inputs, insert + "labels.add(\"p\");")).isZero();
        String snapshot = "record Slice(List<String> labels) { public List<String> labels() { return new ArrayList<>(labels); } }";
        assertThat(issues(snapshot, inputs, insert + "slice.labels().add(\"p\");")).isZero();
        String noDependency = "record Slice(List<String> labels) { public int hashCode() { return 7; } "
                + "public boolean equals(Object other) { return this == other; } }";
        assertThat(issues(noDependency, inputs, insert + "labels.add(\"p\");")).isZero();
    }

    private int issues(String parameters, String body) {
        return issues(POINT, parameters, body);
    }

    private int issues(String model, String parameters, String body) {
        String source = "import java.util.*;\n" + model
                + "class Index { public void add(" + parameters + ") { " + body + " } }";
        return RuleTests.checkProject(new MutableMapKeyRule(), Map.of("Index.java", source)).size();
    }
}
