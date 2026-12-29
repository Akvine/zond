package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalStreamPrecisionTest {
    public List<Integer> lines(String body) {
        String source = """
                import java.util.*;
                import java.util.stream.*;
                class Inspect {
                    public void use(List<Integer> ids, List<Integer> other, boolean flag) {
                        %s
                    }
                }
                """.formatted(body);
        return RuleTests.lines(new OptionalMisuseRule(), source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ids.stream().findFirst().get();", "ids.stream().sorted().findAny().get();",
            "ids.stream().mapToInt(Integer::intValue).max().getAsInt();",
            "ids.stream().mapToLong(Integer::longValue).min().getAsLong();",
            "ids.stream().mapToDouble(Integer::doubleValue).average().getAsDouble();"})
    public void aSizeCheckWorksOnlyOnTheRightBranch(String read) {
        String code = """
                if (ids.isEmpty()) { READ }
                if (!ids.isEmpty()) { READ }
                if (ids.size() >= 0) { READ }
                if (ids.size() != 0) { READ }
                if (1 <= ids.size()) { READ }
                if (ids.size() == 0) { READ }
                if (ids.isEmpty()) { return; }
                READ
                """.replace("READ", read);
        assertThat(lines(code)).containsExactly(5, 7, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ids.clear();", "alias.clear();", "ids.remove(0);", "ids.subList(0,ids.size()).clear();",
            "ids.removeIf(n -> true);", "ids = other;"})
    public void invalidatesTheProofAfterContentRemovalOrReassignment(String operation) {
        String before = "List<Integer> alias = ids; if (alias.isEmpty()) { return; } ";
        String read = " ids.stream().findFirst().get();";
        assertThat(lines(before + operation + read)).hasSize(1);
        assertThat(lines(before + "ids.set(0, 3);" + read)).isEmpty();
    }

    @Test
    public void addingMustBeMandatoryAndTheAddedCollectionMustContainAnElement() {
        String read = " ids.stream().findFirst().get();";
        assertThat(lines("ids.add(1);" + read)).isEmpty();
        assertThat(lines("ids.addAll(List.of(1));" + read)).isEmpty();
        assertThat(lines("if (flag) { ids.add(1); } else { ids.add(2); }" + read)).isEmpty();
        assertThat(lines("if (flag) { ids.add(1); }" + read)).hasSize(1);
        assertThat(lines("ids.addAll(List.of());" + read)).hasSize(1);
        assertThat(lines("ids.add(1); ids.clear();" + read)).hasSize(1);
    }

    @Test
    public void aMatchMustReferToTheSameListAndPredicateBeforeAnyReplacement() {
        String read = "ids.stream().filter(n -> n > 2).mapToInt(Integer::intValue).max().getAsInt();";
        String guard = "if (ids.stream().anyMatch(x -> x > 2)) {";
        assertThat(lines(guard + read + "}")).isEmpty();
        assertThat(lines(guard.replace("ids", "other") + read + "}")).hasSize(1);
        assertThat(lines(guard.replace("if (", "if (!") + read + "}")).hasSize(1);
        assertThat(lines(guard + "ids.set(0, 1);" + read + "}")).hasSize(1);
        assertThat(lines(guard + read.replace("n > 2", "n > 7") + "}")).hasSize(1);
    }

    @Test
    public void parameterRenamingDoesNotRewriteStringLiterals() {
        String body = """
                List<String> words = words();
                if (words.stream().anyMatch(x -> x.equals("x"))) {
                    words.stream().filter(y -> y.equals("x")).findFirst().get();
                    words.stream().filter(y -> y.equals("y")).findFirst().get();
                }
                """;
        assertThat(lines(body)).containsExactly(8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Stream.of(1,2).distinct().findFirst().get();",
            "Stream.ofNullable(1).mapToInt(Integer::intValue).max().getAsInt();",
            "List.of(1,2).stream().skip(1).findAny().get();",
            "Stream.of(1).reduce(Integer::sum).get();", "IntStream.rangeClosed(1,1).min().getAsInt();",
            "LongStream.range(1,3).skip(1).max().getAsLong();", "DoubleStream.of(1).limit(1).average().getAsDouble();",
            "IntStream.of(new int[]{1, 2}).skip(1).max().getAsInt();"})
    public void aKnownLowerBoundCanProveAPresentValue(String body) {
        assertThat(lines(body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"IntStream.range(1,1).max().getAsInt();", "Stream.of(1).limit(0).findFirst().get();",
            "IntStream.of(1,1).distinct().skip(1).findAny().getAsInt();",
            "List.of(2,3).stream().limit(1).skip(1).findFirst().get();", "Stream.<Integer>empty().reduce(Integer::sum).get();",
            "Stream.of(1).filter(x -> x>3).min(Comparator.naturalOrder()).get();",
            "LongStream.rangeClosed(2,1).findFirst().getAsLong();",
            "IntStream.of(new int[0]).min().getAsInt();"})
    public void zeroRemainingElementsAreNotSafe(String body) {
        assertThat(lines(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@lombok.Data class Reply { private List<String> rows; }",
            "class Reply { private List<String> rows; public List<String> getRows() { return this.rows; } }",
            "record Reply(List<String> rows) {}"
    })
    public void repeatedDirectAccessRequiresAnUnchangedOwnerAndBackingList(String declaration) {
        String read = declaration.startsWith("record") ? "rows()" : "getRows()";
        String code = """
                import java.util.*;
                %s
                class Processor {
                    public void select(Reply response, Reply other) {
                        List<String> saved = response.ACCESS;
                        boolean exists = response.ACCESS.stream().anyMatch(x -> x != null && x.equals("code"));
                        if (exists) {
                            CHANGE
                            response.ACCESS.stream().filter(it -> it != null && it.equals("code")).findFirst().get();
                        }
                    }
                }
                """.formatted(declaration).replace("ACCESS", read);
        assertThat(RuleTests.lines(new OptionalMisuseRule(), code.replace("CHANGE", ""))).isEmpty();
        for (String change : List.of("response = other;", "response." + read + ".clear();",
                "saved.clear();", "alter(response." + read + ");", "update(response);")) {
            assertThat(RuleTests.lines(new OptionalMisuseRule(), code.replace("CHANGE", change)))
                    .as(change).containsExactly(9);
        }
    }

    @Test
    public void aMethodReturningADifferentListOnEachCallIsNeverATrivialGetter() {
        String code = """
                import java.util.*;
                class Reply {
                    public List<String> getRows() { return read(); }
                    public void select(Reply reply) {
                        if (reply.getRows().stream().anyMatch(row -> row.equals("code"))) {
                            reply.getRows().stream().filter(it -> it.equals("code")).findFirst().get();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new OptionalMisuseRule(), code)).containsExactly(6);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Optional", "OptionalInt", "OptionalLong", "OptionalDouble"})
    public void unboundReferencesReadOnlyElementsThatReachTheOperation(String type) {
        String suffix = type.substring("Optional".length());
        String operation = suffix.isEmpty() ? "map" : "mapTo" + suffix;
        String method = suffix.isEmpty() ? "get" : "getAs" + suffix;
        String reference = type + "::" + method;
        String end = "." + operation + "(" + reference + ").toArray();";
        String guard = ".filter(" + type + "::isPresent)";
        String list = type.equals("Optional") ? "List<Optional<Integer>>" : "List<" + type + ">";
        String body = """
                import java.util.*;
                class Reader {
                    public void run(TYPE items) {
                        items.stream()END
                        items.stream()GUARDEND
                        items.stream().filter(it -> !it.isEmpty())END
                        items.stream().filter(it -> it.isEmpty())END
                        items.stream().limit(0)END
                        items.stream().OP(REF);
                        try { items.stream()END } catch (NoSuchElementException ex) { }
                        try { items.stream()END } catch (IllegalStateException ex) { }
                        TYPE present = items.stream()GUARD.toList();
                        present.stream()END
                        items.stream()GUARD.forEach(REF);
                        items.stream().forEach(REF);
                    }
                }
                """.replace("TYPE", list).replace("GUARD", guard).replace("END", end)
                .replace("OP", operation).replace("REF", reference);
        assertThat(RuleTests.lines(new OptionalMisuseRule(), body)).containsExactly(4, 7, 11, 15);
    }

    @Test
    public void aNewMappingCanIntroduceOrRemoveEmptyValues() {
        String body = """
                List<Optional<Integer>> values = items();
                values.stream().map(x -> Optional.of(2)).map(Optional::get).toList();
                values.stream().filter(Optional::isPresent).map(x -> Optional.<Integer>empty()).map(Optional::get).toList();
                Stream.of(Optional.of(1)).map(Optional::get).toList();
                List.of(Optional.empty()).stream().map(Optional::get).toList();
                """;
        assertThat(lines(body)).containsExactly(7, 9);
    }

    @Test
    public void evenOneEmptyElementCanFailBeforeASecondIteration() {
        String body = """
                Optional<Integer> entry = filled ? Optional.of(1) : Optional.empty();
                List<Optional<Integer>> items = List.of(entry);
                items.stream().filter(Optional::isPresent).map(Optional::get).toList();
                items.stream().map(Optional::get).toList();
                Stream.of(entry).map(Optional::get).toArray();
                items.stream().limit(1).forEach(Optional::get);
                """;
        assertThat(lines(body)).containsExactly(8, 9, 10);
    }
}
