package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import accuracy.ResponseEquality;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EqualsInstanceofInHierarchyRule;

public class EqualityHierarchyPrecisionTest {
    private List<String> problems(String declarations) {
        return RuleTests.checkProject(new EqualsInstanceofInHierarchyRule(), Map.of("Data.java", declarations))
                .stream().map(Violation::message).toList();
    }

    @Test
    public void checksLombokAgainstGeneratedEqualityForBothKindsOfParent() throws IOException {
        ResponseEquality.FixedAnswer first = new ResponseEquality.FixedAnswer();
        ResponseEquality.FixedAnswer second = new ResponseEquality.FixedAnswer();
        assertThat(first.getStatus()).isSameAs(second.getStatus());
        assertThat(first).isEqualTo(second);
        ResponseEquality.VariableAnswer left = new ResponseEquality.VariableAnswer();
        ResponseEquality.VariableAnswer right = new ResponseEquality.VariableAnswer();
        left.setId("one");
        right.setId("two");
        assertThat(left.getId()).isNotEqualTo(right.getId());
        assertThat(left.toString()).isNotEqualTo(right.toString());
        assertThat(left).isEqualTo(right);
        Map<ResponseEquality.VariableAnswer, Integer> results = new HashMap<>();
        results.put(left, 1);
        results.put(right, 2);
        assertThat(results).hasSize(1).containsEntry(left, 2);
        String source = Files.readString(Path.of("src/test/java/accuracy/ResponseEquality.java"));
        assertThat(problems(source)).filteredOn(message -> message.contains("'VariableAnswer'")).hasSize(1);
    }

    @Test
    public void recognizesImportedEnumEntriesAndStaticConstantsButNotFieldsThatOnlyLookConstant() {
        Map<String, String> files = Map.of(
                "Status.java", "package codes; public enum Status { READY, FAILED }",
                "Result.java", """
                        package api;
                        import codes.Status;
                        @Data class Result {
                            private final Status status = Status.READY;
                            private final int code = 200 + 1;
                            protected final String label = "fixed";
                            private static String diagnostic;
                            private transient String cache;
                        }
                        @Data class Answer extends Result { int count; }
                        @Data class Reassigned { private Status status = Status.READY; }
                        @Data class Changeable extends Reassigned { int count; }
                        @Data class Event { private final String id = UUID.randomUUID().toString(); }
                        @Data class Notice extends Event { String content; }
                        """);
        assertThat(RuleTests.checkProject(new EqualsInstanceofInHierarchyRule(), files))
                .extracting(Violation::message).satisfiesExactlyInAnyOrder(
                        issue -> assertThat(issue).contains("'Changeable'"),
                        issue -> assertThat(issue).contains("'Notice'"));
    }

    @Test
    public void recognizesExplicitCanEqualChecksOnBothSides() {
        String source = """
                class Point {
                    int x;
                    public boolean equals(Object other) {
                        return other instanceof Point that && that.canEqual(this) && that.x == x;
                    }
                    protected boolean canEqual(Object value) { return value instanceof Point; }
                }
                class ColorPoint extends Point {
                    int color;
                    protected boolean canEqual(Object value) { return value instanceof ColorPoint; }
                    public boolean equals(Object other) {
                        return other instanceof ColorPoint that && super.equals(other) && that.color == color;
                    }
                }
                """;
        assertThat(problems(source)).isEmpty();
        assertThat(problems(source.replace("that.canEqual(this) && ", ""))).hasSize(1);
        assertThat(problems(source.replace("instanceof ColorPoint;", "instanceof Point;"))).hasSize(1);
    }

    @Test
    public void anOverloadedEqualsAndAnUnrelatedAnnotationDoNotDetermineObjectEquality() {
        assertThat(problems("""
                class Plain {
                    int x;
                    public boolean equals(Plain other) { return other instanceof Plain && x == other.x; }
                }
                class More extends Plain { int y; }
                """)).isEmpty();
        assertThat(problems("""
                @Data class Base { int id; }
                @Other(callSuper = true) @Data class Child extends Base { int quantity; }
                """)).hasSize(1);
    }

    @Test
    public void keepsVariableStateWhenAccessorsAreDynamicOrConstructorsSupplyValues() {
        assertThat(problems("""
                @Data class Generated { private final int code = 1; public int getCode() { return lookup(); } }
                @Data class Answer extends Generated { int count; }
                @Data class Parameter { private final int code; Parameter(int input) { code = input; } }
                @Data class Option extends Parameter { int count; Option(int n) { super(n); } }
                """)).hasSize(2);
    }

    @Test
    public void finalFieldsCanBeIrrelevantInTheChildAsWell() {
        assertThat(problems("""
                @Data class Base { private int code; }
                class Fixed extends Base { private final int formatVersion = 2; }
                class Mutable extends Base { private int formatVersion = 2; }
                @Data class ResetsEquality extends Base { private final int formatVersion = 2; }
                """)).satisfiesExactlyInAnyOrder(
                        issue -> assertThat(issue).contains("'Mutable'"),
                        issue -> assertThat(issue).contains("'ResetsEquality'"));
    }

    @Test
    public void associatesMapKeysWithTheRightDeclarationAndAnOptionalExplanation() {
        Map<String, String> files = Map.of(
                "inbox/Key.java", """
                        package inbox;
                        @Data class Base { String uuid; }
                        @Data @ToString(callSuper = true) public class Key extends Base { int number; }
                        """,
                "archive/Key.java", """
                        package archive;
                        @Data class Base { String uuid; }
                        @Data public class Key extends Base { int number; }
                        """,
                "app/Indexes.java", """
                        package app;
                        import java.util.Map;
                        import inbox.Key;
                        class Indexes {
                            Map<Key, archive.Key> results;
                        }
                        """);
        EqualsInstanceofInHierarchyRule rule = new EqualsInstanceofInHierarchyRule();
        List<Violation> findings = RuleTests.checkProject(rule, files);
        assertThat(findings).hasSize(2).allMatch(issue -> issue.steps().isEmpty());
        Violation unused = findings.stream().filter(issue -> issue.file().startsWith("archive")).findFirst().orElseThrow();
        assertThat(unused.errorLevel()).isEqualTo(ErrorLevel.INFO);
        assertThat(unused.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.checkProject(rule, files)).filteredOn(issue -> issue.file().startsWith("inbox"))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MINOR);
                    assertThat(issue.message()).contains("ToString", "equals");
                    assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(3, 5);
                    assertThat(issue.reportMessage()).contains("Indexes.java:5", "Map");
                });
    }

    @Test
    public void customCollectionsAndCallsWithUnrelatedSignaturesDoNotProveComparison() {
        String source = """
                @Data class Parent { int id; }
                @Data class Account extends Parent { String owner; }
                class Map<K,V> {}
                class Controller {
                    Map<Account, String> clients;
                    void remove(Account value) {}
                    void invoke(Account account) { remove(account); }
                }
                """;
        List<Violation> findings = RuleTests.checkProject(new EqualsInstanceofInHierarchyRule(),
                Map.of("Controller.java", source));
        assertThat(findings).singleElement().satisfies(issue -> assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO));
    }

    @Test
    public void aDirectComparisonSelectsTheQualifiedArgumentType() {
        Map<String, String> files = Map.of(
                "one/Key.java", "package one; @Data class Base { int id; } @Data public class Key extends Base {}",
                "two/Key.java", "package two; @Data class Base { int id; } @Data public class Key extends Base {}",
                "Use.java", "class Use { boolean same(two.Key a, two.Key b) { return a.equals(b); } }");
        assertThat(RuleTests.checkProject(new EqualsInstanceofInHierarchyRule(), files))
                .satisfiesExactlyInAnyOrder(
                        issue -> assertThat(issue.file().startsWith("one") && issue.errorLevel() == ErrorLevel.INFO).isTrue(),
                        issue -> assertThat(issue.file().startsWith("two") && issue.errorLevel() == ErrorLevel.MINOR).isTrue());
    }

    @Test
    public void comparisonCannotBeInferredFromAnUnrelatedSignatureOrAnIdentityMap() {
        String source = """
                import java.util.*;
                @Data class Base { String id; }
                @Data class Row extends Base { int number; }
                class Client {
                    Map<Row, String> byIdentity = new IdentityHashMap<>();
                    Set<Row> ordered = new TreeSet<>(Comparator.comparing(Row::getNumber));
                    boolean equals(Row row, int n) { return row.getNumber() == n; }
                    boolean compare(Row row) { return equals(row, 2) || row.equals(null) || row.equals(row); }
                }
                """;
        assertThat(scan(source)).singleElement().satisfies(issue -> assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO));
    }

    @Test
    public void recognizesComparisonsThroughHashOperationsAndStreamDistinct() {
        String source = """
                import java.util.*;
                @Data class Base { String id; }
                @Data class Row extends Base { int number; }
                class Client {
                    public void compute(Row a, Row b, List<Row> rows, Map<Object, Integer> index) {
                        %s
                    }
                }
                """;
        for (String action : List.of("index.put(a, 1);", "index.get(a);", "rows.stream().distinct().count();",
                "rows.stream().collect(java.util.stream.Collectors.toSet());", "Objects.equals(a, b);",
                "rows.stream().filter(Objects::nonNull).distinct().count();")) {
            assertThat(scan(source.formatted(action))).as(action).singleElement().satisfies(issue ->
                    assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MINOR));
        }
        for (String action : List.of("rows.stream().map(Row::getNumber).distinct().count();",
                "index.put(1, a.getNumber());", "rows.get(0).getNumber();")) {
            assertThat(scan(source.formatted(action))).as(action).singleElement().satisfies(issue ->
                    assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO));
        }
    }

    @Test
    public void generatedParentComparedToAChildWithAnExplicitOverrideCanBeAsymmetric() throws IOException {
        ResponseEquality.Variable parent = new ResponseEquality.Variable();
        ResponseEquality.ManualAnswer child = new ResponseEquality.ManualAnswer();
        parent.setId("AA");
        child.setId("AA");
        assertThat(parent.equals(child)).isTrue();
        assertThat(child.equals(parent)).isFalse();
        String source = Files.readString(Path.of("src/test/java/accuracy/ResponseEquality.java"));
        assertThat(problems(source)).anySatisfy(issue -> assertThat(issue).contains("'ManualAnswer'", "симметр"));
    }

    @Test
    public void anInstanceofUnrelatedToTheComparedArgumentDoesNotProveAsymmetry() {
        assertThat(problems("""
                class Parent {
                    Object item;
                    public boolean equals(Object other) { return item instanceof String && super.equals(other); }
                }
                class Child extends Parent {
                    public boolean equals(Object other) { return other instanceof Child && super.equals(other); }
                }
                """)).isEmpty();
        assertThat(problems("""
                class Parent {
                    int n;
                    public boolean equals(Object value) { return value instanceof Parent that && that.n == n; }
                }
                class Child extends Parent {
                    public boolean equals(Object other) { return other instanceof Parent && super.equals(other); }
                }
                """)).isEmpty();
    }

    private List<Violation> scan(String source) {
        return RuleTests.check(new EqualsInstanceofInHierarchyRule(), source);
    }
}
