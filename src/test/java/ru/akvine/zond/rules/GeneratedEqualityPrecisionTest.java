package ru.akvine.zond.rules;

import lombok.Data;
import lombok.EqualsAndHashCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EqualsInstanceofInHierarchyRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class GeneratedEqualityPrecisionTest {
    public static final String PARENT = """
            import lombok.*;
            %s public abstract class Base {
                %s
            }
            class SameEquality extends Base {}
            @Data class Child extends SameEquality { private final int serial = 3; }
            """;
    public static final String EXAMPLES = """
            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;
            @Data class Base { private int businessId; }
            @Data class Item extends Base { private int quantity; }
            class Use {
                public void example(Item a, Item b, List<Item> rows) {
                    %s
                }
            }
            """;

    @EqualsAndHashCode(onlyExplicitlyIncluded = true)
    public abstract static class Base {
        public int id;
        public int revision;

        @EqualsAndHashCode.Include
        public int key() {
            return id;
        }
    }

    public static class Inherited extends Base {
    }

    @Data
    @EqualsAndHashCode(callSuper = false)
    public static class Item extends Inherited {
        private final int serial = 3;
    }

    @Test
    public void verifiesLossOfInheritedKeyWithLombokAndJdkCollections() {
        Inherited baseLeft = new Inherited();
        Inherited baseRight = new Inherited();
        baseLeft.id = 1;
        baseRight.id = 2;
        assertThat(baseLeft).isNotEqualTo(baseRight);
        Item first = new Item();
        Item second = new Item();
        first.id = 1;
        second.id = 2;
        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
        assertThat(Set.copyOf(List.of(first, second))).hasSize(1);
        String model = PARENT.formatted("@EqualsAndHashCode(onlyExplicitlyIncluded = true)",
                "public int id, revision; @EqualsAndHashCode.Include public int key() { return id; }");
        assertThat(findings(model)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("'Child'", "'Base'", "'key()'"));
        assertThat(findings(model.replace("return id;", "return 4;"))).isEmpty();
    }

    @Test
    public void tracksTheSelectedMembersOfEqualsSeparatelyFromToString() {
        for (String parent : List.of(
                "@Data class Base { @EqualsAndHashCode.Exclude public int id; }",
                "@EqualsAndHashCode(exclude = {\"id\"}) class Base { public int id; }",
                "@EqualsAndHashCode(of = \"fixed\") class Base { public int id; public final int fixed = 4; }",
                "@EqualsAndHashCode(onlyExplicitlyIncluded = true) class Base { public int id; }",
                "@EqualsAndHashCode class Base { public transient int id; }",
                "@EqualsAndHashCode class Base { public int id; @EqualsAndHashCode.Include(replaces = \"id\")"
                        + " public int stable() { return 1; } }")) {
            assertThat(findings(parent + " @Data class Row extends Base { int serial; }")).as(parent).isEmpty();
        }
        for (String parent : List.of(
                "@Data class Base { @ToString.Exclude public int id; }",
                "@EqualsAndHashCode(of = {\"id\"}) class Base { public int id; }",
                "@EqualsAndHashCode class Base { @EqualsAndHashCode.Include public transient int id; }",
                "@EqualsAndHashCode class Base { public int id; @EqualsAndHashCode.Include(replaces = \"id\")"
                        + " public int key() { return id; } }")) {
            assertThat(findings(parent + " @Value class Row extends Base { int serial; }")).as(parent).hasSize(1);
        }
    }

    @Test
    public void appliesGetterPolicyAtTheDeclaringClassAndFollowsCallSuper(@TempDir Path directory) {
        String base = """
                package model;
                @EqualsAndHashCode public class Base { public int id; public int getId() { return 7; } }
                """;
        String middle = """
                package shared;
                @EqualsAndHashCode(callSuper = true) public class Shared extends model.Base {}
                """;
        String child = "package local; @Data public class Entry extends shared.Shared { private int serial; }";
        ProjectFixture app = new ProjectFixture(directory)
                .write("lombok.config", "lombok.equalsAndHashCode.doNotUseGetters = true\n")
                .source("model/Base.java", base)
                .write("model/lombok.config", "lombok.equalsAndHashCode.callSuper = warn\n")
                .source("shared/Shared.java", middle)
                .write("local/lombok.config", "lombok.equalsAndHashCode.doNotUseGetters = false\n")
                .source("local/Entry.java", child);
        assertThat(app.check(new EqualsInstanceofInHierarchyRule())).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("'Entry'", "'id'"));
        app.source("model/Base.java", base.replace("@EqualsAndHashCode",
                "@EqualsAndHashCode(doNotUseGetters = false)"));
        assertThat(app.check(new EqualsInstanceofInHierarchyRule())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Map.of(a, 1, b, 2);", "Map.ofEntries(Map.entry(a, 1), Map.entry(b, 2));",
            "Collections.frequency(rows, b);", "Set.of(a, b);", "Set.copyOf(rows);",
            "new HashSet<>(rows);", "Collection<Object> sink = new LinkedHashSet<>(); sink.add(a);",
            "Set<Object> sink = new HashSet<>(); sink.addAll(rows);",
            "Stream.of(a, b).distinct().toList();", "Arrays.stream(new Item[]{a, b}).distinct().count();",
            "Stream<Item> pipeline = rows.stream().distinct(); pipeline.toList();",
            "rows.stream().collect(Collectors.toMap(Function.identity(), Item::getQuantity));",
            "rows.stream().collect(Collectors.groupingBy(r -> r, HashMap::new, Collectors.counting()));",
            "rows.stream().collect(Collectors.toCollection(LinkedHashSet::new));",
            "List.of(a).equals(List.of(b));", "Arrays.deepEquals(new Object[]{a}, new Object[]{b});",
            "Objects.hash(a);", "a.hashCode();", "rows.stream().anyMatch(b::equals);",
            "rows.stream().filter(Predicate.isEqual(a)).count();",
            "Map<Object, Integer> index = new HashMap<>(); Object alias = a; index.put(alias, 1);"
    })
    public void explainsTheFirstEqualityUse(String action) {
        EqualsInstanceofInHierarchyRule rule = new EqualsInstanceofInHierarchyRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, EXAMPLES.formatted(action))).singleElement().satisfies(issue -> {
            assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MINOR);
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.CONFIRMED);
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(5, 8);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Map.of(1, a, 2, b);", "Map.ofEntries(Map.entry(1, a), Map.entry(2, b));",
            "List.of(a, b);", "List.copyOf(rows);", "new ArrayList<>(rows);",
            "Collection<Object> sink = new LinkedList<>(); sink.add(a);",
            "Set<Item> sink = Collections.newSetFromMap(new IdentityHashMap<>()); sink.add(a); sink.contains(b);",
            "Stream.of(a, b).limit(0).distinct().toList();", "rows.stream().distinct();",
            "Stream<Item> pipeline = rows.stream().distinct();",
            "rows.stream().collect(Collectors.toMap(Item::getQuantity, Function.identity()));",
            "rows.stream().collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));",
            "rows.stream().collect(Collectors.toCollection(ArrayList::new));",
            "List.of(a).equals(List.of(a));", "Collections.singleton(a).contains(a);",
            "System.identityHashCode(a);", "rows.stream().anyMatch(candidate -> candidate == a);",
            "rows.stream().filter(Predicate.isEqual(b));"
    })
    public void valuesAndSkippedOrCustomComparisonsRemainAdvisory(String action) {
        assertThat(findings(EXAMPLES.formatted(action))).singleElement().satisfies(issue -> {
            assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO);
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        });
    }

    public static List<Violation> findings(String source) {
        return RuleTests.checkProject(new EqualsInstanceofInHierarchyRule(), Map.of("Items.java", source));
    }

    @Test
    public void doesNotSuggestCopyingTheWholeParentKeyWhenAnotherMemberIsACredential() {
        String source = """
                @Data class Base { int minimum; String password; }
                @EqualsAndHashCode(callSuper = true) class Mid extends Base { int maximum; }
                @Data class Entry extends Mid { int quantity; }
                """;
        assertThat(findings(source)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("'maximum'", "секрет").doesNotContain("callSuper = true"));
        assertThat(findings(source.replace("String password;", "@EqualsAndHashCode.Exclude String password;")))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("callSuper = true"));
    }
}
