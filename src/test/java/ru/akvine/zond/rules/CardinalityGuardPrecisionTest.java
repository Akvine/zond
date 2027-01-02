package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.ListGetFirstWithoutCheckRule;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class CardinalityGuardPrecisionTest {
    private static final String STORE = """
            import java.util.List;
            import static org.assertj.core.api.Assertions.assertThat;
            public class Store {
                public String read(List<String> rows, boolean enabled) {
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "if (rows.isEmpty()) { return rows.get(0); } return null;",
            "if (!rows.isEmpty()) { return null; } return rows.get(0);",
            "return rows.isEmpty() ? rows.get(0) : null;",
            "if (rows.size() <= 1) { return rows.get(0); } return null;",
            "if (0 == rows.size()) { return rows.get(0); } return null;",
            "if (!rows.isEmpty() || enabled) { return rows.get(0); } return null;",
            "if (rows.size() != 1) { return rows.get(0); } return null;",
            "if (rows.isEmpty()) { return null; } rows.clear(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = List.of(); return rows.get(0);",
            "List<String> other = rows; if (rows.size() == 0) { return null; } other.clear(); return rows.get(0);",
            "if (rows.size() == 1) { rows.subList(0, 1).clear(); return rows.get(0); } return null;",
            "boolean empty = rows.isEmpty(); rows.removeIf(x -> true); if (empty) { return null; } return rows.get(0);",
            "assertThat(rows).hasSize(0); return rows.get(0);",
            "assertThat(rows).isNotEmpty(); rows.clear(); return rows.get(0);",
            "assertThat(rows).hasSizeGreaterThanOrEqualTo(0); return rows.get(0);"
    })
    public void aCheckOnTheWrongPathOrBeforeAMutationIsNotProof(String body) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STORE.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (!rows.isEmpty() && enabled) { return rows.get(0); } return null;",
            "if (rows.isEmpty() || !enabled) { return null; } return rows.get(0);",
            "if (0 >= rows.size()) { return null; } return rows.get(0);",
            "return rows.size() != 0 ? rows.get(0) : null;",
            "int count = rows.size(); if (count < 1) { return null; } return rows.get(0);",
            "List<String> other = rows; if (other.isEmpty()) { return null; } return rows.get(0);",
            "if (rows.size() == 0) { return null; } rows.sort(String::compareTo); return rows.get(0);",
            "assertThat(rows).hasSize(1); return rows.get(0);",
            "assertThat(rows).as(\"data\").isNotEmpty(); return rows.get(0);",
            "assertThat(rows).hasSizeGreaterThan(0); return rows.get(0);",
            "assertThat(rows.size()).isGreaterThanOrEqualTo(1); return rows.get(0);",
            "org.junit.jupiter.api.Assertions.assertEquals(2, rows.size()); return rows.get(0);"
    })
    public void strictLowerBoundsAliasesAndAssertionsEstablishPresence(String body) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STORE.formatted(body))).isEmpty();
    }

    @Test
    public void arrayChecksMustHoldOnTheReadSideOfTheBranch() {
        String code = """
                public class Load {
                    public Row[] read() { return query(); }
                    public Row first() {
                        Row[] items = read();
                        if (items.length == 0) { return items[0]; }
                        return null;
                    }
                }
                """;
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, code)).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("== 0", "!= 0"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("== 0", "!= 0").replace("return items[0]", "items = read(); return items[0]")))
                .hasSize(1);
    }

    @Test
    public void hardAssertionsProveTheRequiredSplitLengthButSoftChecksDoNot() {
        String source = """
                import static org.assertj.core.api.Assertions.assertThat;
                public class Parse {
                    public String item(String input) {
                        String[] parts = input.split(",");
                        assertThat(parts).hasSize(3);
                        return parts[2];
                    }
                }
                """;
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("hasSize(3)", "hasSizeGreaterThan(2)"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("hasSize(3)", "hasSize(2)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("assertThat(parts)", "softly.assertThat(parts)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("return parts", "parts = input.split(\";\"); return parts")))
                .hasSize(1);
    }

    @Test
    public void removingThroughAViewReallyInvalidatesTheEarlierCheck() {
        List<String> rows = new ArrayList<>(List.of("one"));
        if (rows.size() == 1) {
            rows.subList(0, 1).clear();
        }
        assertThrows(IndexOutOfBoundsException.class, () -> rows.get(0));
    }

    private static final String STREAM = """
            import java.util.*;
            import java.util.function.Predicate;
            class Service {
                public List<String> select(List<List<String>> rows, boolean enabled) {
                    return rows.stream().filter(%s)%s.map((List<String> group) -> %s).toList();
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"part -> !part.isEmpty()", "part -> part.size() >= 1", "part -> part.get(1) != null",
            "part -> enabled && part.size() > 0", "Predicate.not(List::isEmpty)", "part -> part.isEmpty() == false"})
    public void onlyUnmodifiedElementsThatPassTheFilterReachMap(String predicate) {
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, STREAM.formatted(predicate, "", "group.get(0)"))).isEmpty();
        assertThat(RuleTests.lines(rule, STREAM.formatted(predicate, ".limit(5)", "group.get(0)"))).isEmpty();
        assertThat(RuleTests.lines(rule, STREAM.formatted(predicate, ".map(x -> other())", "group.get(0)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, STREAM.formatted(predicate, ".peek(List::clear)", "group.get(0)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, STREAM.formatted(predicate, "", "{ group.clear(); return group.get(0); }")))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"part -> part.isEmpty()", "part -> enabled || part.size() > 0",
            "part -> enabled || part.get(1) != null", "part -> enabled ? part.get(1) != null : true",
            "part -> part.size() >= 0", "part -> !part.isEmpty() && discard(part)", "part -> !other.isEmpty()"})
    public void filtersMustProtectEveryAcceptedValue(String predicate) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STREAM.formatted(predicate, "", "group.get(0)")))
                .hasSize(1);
    }

    @Test
    public void addingAnElementDoesNotProtectAgainstALaterClearViaAnotherReference() {
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        for (String action : List.of("other.clear();", "other.subList(0, other.size()).clear();",
                "if (enabled) { other.remove(0); }", "consume(other);", "other.removeFirst();")) {
            String body = "List<String> other = rows; rows.add(first); " + action + " return rows.get(0);";
            assertThat(RuleTests.lines(rule, STORE.formatted(body))).as(action).hasSize(1);
        }
        assertThat(RuleTests.lines(rule, STORE.formatted("List<String> alias = rows; alias.add(first); return rows.get(0);")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, STORE.formatted("rows.add(first); if (enabled) { rows.clear(); return rows.get(0); } return null;")))
                .hasSize(1);
    }

    @Test
    public void unrelatedUtilityWithTheSameNameDoesNotProveCardinality() {
        String source = STORE.formatted("if (CollectionUtils.isEmpty(rows)) { return null; } return rows.get(0);");
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, "import org.springframework.util.CollectionUtils;\n" + source)).isEmpty();
        assertThat(RuleTests.lines(rule, "import custom.CollectionUtils;\n" + source)).hasSize(1);
        assertThat(RuleTests.lines(rule, source + "\nclass CollectionUtils { public static boolean isEmpty(List<?> values) { return false; } }"))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return switch (rows.size()) { case 1 -> rows.get(0); default -> null; };",
            "return switch (rows.size()) { case 0 -> null; default -> rows.get(0); };",
            "int n = rows.size(); switch (n) { case 1, 2: return rows.get(0); default: return null; }",
            "switch (rows.size()) { case 0: return null; case 1: return rows.get(0); default: return null; }",
            "if (!rows.isEmpty()) { java.util.Collections.sort(rows); return rows.get(0); } return null;",
            "if (rows.isEmpty()) { return null; } log(\"%s\".formatted(rows)); return rows.get(0);",
            "org.springframework.util.Assert.notEmpty(rows, \"rows\"); return rows.get(0);",
            "List<String> copy = List.copyOf(rows); if (copy.isEmpty()) { return null; } log(copy); return copy.get(0);",
            "List<String> copy = rows.stream().filter(x -> enabled).toList(); if (copy.isEmpty()) { return null; } log(copy); return copy.get(0);"
    })
    public void positiveSwitchCasesAndSizePreservingOperations(String body) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STORE.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return switch (rows.size()) { case 0, 1 -> rows.get(0); default -> null; };",
            "return switch (rows.size()) { case 1 -> null; default -> rows.get(0); };",
            "switch (rows.size()) { case 0: log(); case 1: return rows.get(0); default: return null; }",
            "switch (rows.size()) { case 1: rows.clear(); return rows.get(0); default: return null; }",
            "switch (rows.size()) { case 0: rows.clear(); default: return rows.get(0); }",
            "int n = rows.size(); rows.clear(); return switch (n) { case 1 -> rows.get(0); default -> null; };",
            "if (rows.isEmpty()) { return null; } custom.Collections.sort(rows); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } other.formatted(rows); return rows.get(0);",
            "custom.Assert.notEmpty(rows, \"rows\"); return rows.get(0);",
            "List<String> copy = java.util.Collections.unmodifiableList(rows); if (copy.isEmpty()) { return null; } rows.clear(); return copy.get(0);",
            "List<String> copy = rows.stream().collect(java.util.stream.Collectors.toList()); if (copy.isEmpty()) { return null; } log(copy); return copy.get(0);",
            "List<String> copy = new java.util.ArrayList<>(List.of(\"x\")); List<String> ref = copy; log(copy.get(0)); ref.clear(); return copy.get(0);"
    })
    public void otherCasesInvalidatedProofAndMutableCollectorsRemainVisible(String body) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STORE.formatted(body))).hasSize(1);
    }

    @Test
    public void sourceOfTheUtilityIsPartOfTheSameScan() {
        String utility = """
                package org.springframework.util;
                import java.util.List;
                public class CollectionUtils {
                    public static boolean isEmpty(List<?> values) { return values == null || values.isEmpty(); }
                    public static String first(List<String> rows) { return isEmpty(rows) ? null : rows.get(0); }
                }
                """;
        String client = "import org.springframework.util.CollectionUtils;\n" + STORE.formatted(
                "if (CollectionUtils.isEmpty(rows)) { return null; } return rows.get(0);");
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.project(java.util.Map.of("CollectionUtils.java", utility, "Store.java", client)))
                .allSatisfy(file -> assertThat(rule.check(file)).isEmpty());
        String unrelated = utility.replace("org.springframework.util", "custom").replace("values == null || values.isEmpty()", "false");
        assertThat(RuleTests.project(java.util.Map.of("CollectionUtils.java", unrelated,
                "Store.java", client.replace("org.springframework.util", "custom"))))
                .allSatisfy(file -> assertThat(rule.check(file)).hasSize(1));
    }

    @Test
    public void fieldsOnDifferentInstancesAndMutationsThroughTheHolder() {
        String code = """
                import java.util.List;
                class Entry {
                    private List<String> rows;
                    public String read(Entry other, Entry next) {
                        if (this.rows.isEmpty()) { return null; }
                        if (other.rows.isEmpty()) { return null; }
                        %s
                        return this.rows.get(0) + other.rows.get(0);
                    }
                }
                """;
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, code.formatted(""))).isEmpty();
        for (String action : List.of("other = next;", "other.rows = List.of();", "other.rows.clear();",
                "Entry alias = other; alias.rows.clear();", "replace(other);", "other.reset();")) {
            assertThat(RuleTests.lines(rule, code.formatted(action))).as(action).hasSize(1);
        }
        assertThat(RuleTests.lines(rule, code.formatted("").replace("other.rows.isEmpty()", "next.rows.isEmpty()")))
                .hasSize(1);
    }

    @Test
    public void downstreamFilteringCanLeaveAnExistingGroupEmpty() {
        String body = """
                import java.util.*;
                import java.util.stream.Collectors;
                class Example {
                    public void print(List<String> rows) {
                        Map<Integer, List<String>> groups = rows.stream().collect(Collectors.groupingBy(String::length, %s));
                        for (List<String> entries : groups.values()) { %s System.out.println(entries.get(0)); }
                    }
                }
                """;
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, body.formatted("Collectors.toList()", ""))).isEmpty();
        assertThat(RuleTests.lines(rule, body.formatted("Collectors.mapping(String::trim, Collectors.toList())", ""))).isEmpty();
        assertThat(RuleTests.lines(rule, body.formatted("Collectors.toList()", "entries.clear();"))).hasSize(1);
        assertThat(RuleTests.lines(rule, body.formatted("Collectors.filtering(String::isBlank, Collectors.toList())", "")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, body.formatted("Collectors.flatMapping(x -> empty(), Collectors.toList())", "")))
                .hasSize(1);
    }

    @Test
    public void aVarargsParameterCanBeAnEmptyInputButAPrimitiveArrayIsOneObject() {
        String method = """
                import java.util.*;
                class Example {
                    public Object read(%s rows) {
                        List<?> copy = Arrays.asList(rows);
                        return copy.get(0);
                    }
                }
                """;
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, method.formatted("String..."))).hasSize(1);
        assertThat(RuleTests.lines(rule, method.formatted("String[]"))).hasSize(1);
        assertThat(RuleTests.lines(rule, method.formatted("int[]"))).isEmpty();
        assertThat(RuleTests.lines(rule, method.formatted("int[][]"))).hasSize(1);
    }

    @Test
    public void aCastOfAMapReadPreservesTheLocalIdentityOfTheResult() {
        String body = STORE.formatted("""
                List<String> group = (List<String>) lookup();
                if (enabled && group.size() == 1) { return group.get(0); }
                return null;
                """);
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, body)).isEmpty();
        assertThat(RuleTests.lines(rule, body.replace("return group.get(0);", "group.clear(); return group.get(0);")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, body.replace("== 1", "!= 1"))).hasSize(1);
    }

    private static final String GROUPS = """
            import java.util.*;
            import java.util.stream.Collectors;
            public class Index {
                public static Map<Integer, List<String>> collect(List<String> rows) {
                    Map<Integer, List<String>> result = new HashMap<>();
                    for (String row : rows) {
                        int key = row.length();
                        %s
                    }
                    return result;
                }
                private String first(List<String> group) {
                    if (group.size() == 1) { return group.get(0); }
                    return group.get(0).strip();
                }
                public String pick(List<String> rows, int key) {
                    Map<Integer, List<String>> map = collect(rows);
                    %s
                    List<String> values = map.get(key);
                    if (values == null) { return null; }
                    return first(values);
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "result.computeIfAbsent(key, k -> new ArrayList<>()).add(row);",
            "List<String> group = result.get(key); if (group == null) { result.put(key, group = new ArrayList<>()); } group.add(row);",
            "List<String> group = result.get(key); if (group == null) { group = new LinkedList<>(); result.put(key, group); } group.add(row);",
            "result.put(key, List.of(row));"
    })
    public void aPrivateHelperCanRelyOnAnUnchangedGroupFilledInEveryCaller(String fill) {
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        String body = GROUPS.formatted(fill, "");
        assertThat(RuleTests.lines(rule, body)).isEmpty();
        assertThat(RuleTests.lines(rule, body.replace("private String first", "public String first"))).hasSize(1);
        assertThat(RuleTests.lines(rule, body.replace("return first(values);", "values.clear(); return first(values);")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, GROUPS.formatted(fill, "map.put(key, List.of());"))).hasSize(1);
        assertThat(RuleTests.lines(rule, GROUPS.formatted(fill, "if (rows.isEmpty()) { return first(rows); }")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, body.replace("return group.get(0).strip();",
                "group.clear(); return group.get(0).strip();"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "result.computeIfAbsent(key, k -> new ArrayList<>());",
            "result.computeIfAbsent(key, k -> new ArrayList<>()).addAll(external());",
            "result.computeIfAbsent(key, k -> new ArrayList<>()).add(row); result.get(key).clear();",
            "List<String> group = result.get(key); if (group == null) { result.put(key, group = new LinkedList<>()); } if (valid(row)) { group.add(row); }",
            "List<String> group = result.get(key); if (group == null) { result.put(key, group = new LinkedList<>()); } group.add(row); mutate(group);",
            "result.put(key, List.of());",
            "result.put(key, external());"
    })
    public void anEmptyGroupOrUnknownUpdateCannotProveThePrivateCalleeSafe(String fill) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), GROUPS.formatted(fill, ""))).hasSize(1);
    }

    @Test
    public void aDeferredReaderCanCaptureAnUnmodifiedChoiceOfFilledMaps() {
        String body = GROUPS.formatted("result.computeIfAbsent(key, k -> new ArrayList<>()).add(row);", "")
                .replace("Map<Integer, List<String>> map = collect(rows);", """
                        Map<Integer, List<String>> chosen = null;
                        for (List<String> batch : List.of(rows)) {
                            Map<Integer, List<String>> index = Index.collect(batch);
                            if (chosen == null || chosen.size() < index.size()) {
                                chosen = index;
                            }
                        }
                        if (chosen == null || !chosen.containsKey(key)) { return null; }
                        final Map<Integer, List<String>> map = chosen;
                        """)
                .replace("List<String> values = map.get(key);", "")
                .replace("if (values == null) { return null; }", "")
                .replace("return first(values);", """
                        java.util.function.Supplier<String> task = () -> first(map.get(key));
                        return task.get();
                        """);
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, body)).isEmpty();
        assertThat(RuleTests.lines(rule, body.replace("return task.get();", "chosen.get(key).clear(); return task.get();")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, body.replace("index = Index.collect(batch);", "index = readExternal(batch);")))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "try { result.computeIfAbsent(key, k -> new LinkedList<>()).add(convert(row)); } catch (RuntimeException ignored) { }",
            "List<String> group = result.get(key); try { if (group == null) { result.put(key, group = new LinkedList<>()); } group.add(convert(row)); } catch (RuntimeException ignored) { }",
            "result.put(key, global = new ArrayList<>()); global.add(row);"
    })
    public void interruptedAddOrEscapeToAFieldCanInvalidateTheGroup(String fill) {
        String body = GROUPS.formatted(fill, "")
                .replace("public class Index {", "public class Index { public static List<String> global;");
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), body)).hasSize(1);
    }

    @Test
    public void aPrivateOverloadOrAnUnrelatedCallAloneCannotJustifyTheRead() {
        String body = GROUPS.formatted("result.put(key, List.of(row));", "");
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, body.replace("return first(values);", "return other.first(List.of(\"item\"));")))
                .hasSize(1);
        String varargs = body.replace("first(List<String> group)", "first(List<String> group, String... names)")
                .replace("return first(values);", """
                        if (key < 2) { return first(List.of(), "a", "b"); }
                        return first(values, "c");
                        """);
        assertThat(RuleTests.lines(rule, varargs)).hasSize(1);
    }

    @Test
    public void aForeignStreamCanProduceAMutableList() {
        String source = STORE.formatted("""
                List<String> result = upstream.stream().toList();
                if (result.isEmpty()) { return null; }
                change(result);
                return result.get(0);
                """);
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(rule, source.replace("List<String> rows", "vendor.Feed upstream"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("List<String> rows", "List<String> upstream"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (org.apache.commons.collections.CollectionUtils.isNotEmpty(rows)) { return rows.get(0); } return null;",
            "if (rows.isEmpty()) { return null; } rows = List.copyOf(rows); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().sorted().toList(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.parallelStream().distinct().sorted(String::compareTo)"
                    + ".collect(java.util.stream.Collectors.toList()); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().limit(2L).toList(); return rows.get(0);",
            "if (enabled && rows.get(index) != null) { return rows.get(0); } return null;",
            "if (rows.get(index) == null) { return null; } return rows.get(0);",
            "if (enabled && rows.get(index).startsWith(prefix)) { return rows.get(0); } return null;"
    })
    public void preservesAProvenFirstElementAcrossCopiesAndSuccessfulReads(String body) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STORE.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (rows.isEmpty()) { return null; } if (enabled) { rows.remove(first); } return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().filter(x -> enabled).toList(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().skip(1).toList(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().limit(0).toList(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().limit(n).toList(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = source.stream().sorted().toList(); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = other.List.copyOf(rows); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().sorted().collect(other.Collectors.toList()); return rows.get(0);",
            "if (rows.isEmpty()) { return null; } rows = rows.stream().sorted().collect(java.util.stream.Collectors.toList());"
                    + " rows.clear(); return rows.get(0);",
            "if (enabled || rows.get(index) != null) { return rows.get(0); } return null;",
            "if (enabled && rows.get(index) == null) { return null; } return rows.get(0);",
            "if (enabled && rows.get(index) != null) { rows.remove(index); return rows.get(0); } return null;",
            "if (rows.get(index) == null || rows.remove(first)) { return rows.get(0); } return null;",
            "if (org.apache.commons.collections.CollectionUtils.isNotEmpty(rows)) { rows.clear(); return rows.get(0); } return null;"
    })
    public void removalSkippedReadOrUnknownSourceCanStillLeaveAnEmptyList(String body) {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), STORE.formatted(body))).hasSize(1);
    }

    @Test
    public void legacyCollectionUtilsSupportsDirectAndStaticImports() {
        String body = STORE.formatted("if (CollectionUtils.isNotEmpty(rows)) { return rows.get(0); } return null;");
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        String owner = "org.apache.commons.collections.CollectionUtils";
        assertThat(RuleTests.lines(rule, "import " + owner + ";\n" + body)).isEmpty();
        assertThat(RuleTests.lines(rule, "import static " + owner + ".isNotEmpty;\n"
                + body.replace("CollectionUtils.", ""))).isEmpty();
        assertThat(RuleTests.lines(rule, "import app.CollectionUtils;\n" + body)).hasSize(1);
    }

    private static final String TWO_READS = """
            import java.util.List;
            public class Delta {
                public int difference(List<Integer> values, List<Integer> other) {
                    if (values.size() == 1) {
                        return 0;
                    }
                    return %s;
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "values.get(1)\n                - values.get(0)",
            "(values.get(1)) - (values.get(0))",
            "Integer.compare(values.get(1), values.get(0))",
            "values.get(0) - values.get(1)"
    })
    public void reportsTheFirstEvaluationAndTheLargestRequiredIndex(String expression) {
        String code = TWO_READS.formatted(expression);
        assertThat(RuleTests.check(new ListGetFirstWithoutCheckRule(), code)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(7);
            assertThat(issue.message()).contains("values.size() > 1").doesNotContain("findFirst");
        });
        String guarded = code.replace("values.size() == 1", "values.size() <= 1");
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), guarded)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "other.get(2) - values.get(0)",
            "other.isEmpty() ? values.get(0) : values.get(1)",
            "other.get(values.get(1)) - values.get(0)",
            "Integer.compare(values.get(1), other.get(0))"
    })
    public void doesNotTransferIndexRequirementsBetweenBranchesOrLists(String expression) {
        assertThat(RuleTests.check(new ListGetFirstWithoutCheckRule(), TWO_READS.formatted(expression)))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("get(0)").doesNotContain(".size() >"));
    }

    @Test
    public void anEmptyFilteredListFailsAtTheFirstEvaluatedOperand() {
        List<Integer> rows = java.util.Arrays.asList(null, (Integer) null);
        List<Integer> filtered = rows.stream().filter(java.util.Objects::nonNull).toList();
        List<Integer> seen = new ArrayList<>();
        java.util.function.IntFunction<Integer> read = index -> {
            seen.add(index);
            return filtered.get(index);
        };
        assertThrows(IndexOutOfBoundsException.class, () -> Integer.compare(read.apply(1), read.apply(0)));
        assertThat(seen).containsExactly(1);
    }
}
