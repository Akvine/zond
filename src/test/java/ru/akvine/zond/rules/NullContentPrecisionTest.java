package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.EmptyOptionalAccessRule;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;
import ru.akvine.zond.rules.logical.IteratorNextWithoutHasNextRule;
import ru.akvine.zond.rules.logical.ListGetFirstWithoutCheckRule;
import ru.akvine.zond.rules.logical.NullStreamSelectionRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NullContentPrecisionTest {
    private static final String METHOD = """
            import java.util.*;
            import java.util.stream.Stream;
            class QueueReader {
                public int read(boolean first) {
                    %s
                }
            }
            """;
    private static final String TEST = """
            Optional<String> value = first ? Optional.of("ready") : Optional.empty();
            Optional<String> copy = value;
            if (%s) { return 0; }
            %s
            return copy.get().length();
            """;
    private final OptionalMisuseRule misuse = new OptionalMisuseRule();

    private List<Integer> lines(ProjectRule rule, String body) {
        return RuleTests.checkProject(rule, Map.of("QueueReader.java", METHOD.formatted(body))).stream()
                .map(issue -> issue.line()).toList();
    }

    private List<Integer> nulls(String body) {
        List<Integer> result = new ArrayList<>(lines(new AlwaysNullDereferenceRule(), body));
        result.addAll(lines(new PossibleNullDereferenceRule(), body));
        return result;
    }

    @Test
    public void contrastsSelectionWithNullableStreamFactoryAtRuntime() {
        assertThatThrownBy(() -> Stream.of((String) null).findFirst()).isInstanceOf(NullPointerException.class);
        assertThat(Stream.ofNullable((String) null).findFirst()).isEmpty();
        assertThatThrownBy(() -> Optional.of("yes").map(item -> (String) null).get())
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "value.isEmpty()", "!value.isPresent()", "org.springframework.util.ObjectUtils.isEmpty(value)",
            "org.apache.commons.lang3.ObjectUtils.isEmpty(value)",
            "!org.apache.commons.lang3.ObjectUtils.isNotEmpty(value)"
    })
    public void distinguishesCheckedAliasFromAssignmentAfterCheck(String condition) {
        String safe = METHOD.formatted(TEST.formatted(condition, ""));
        String changed = METHOD.formatted(TEST.formatted(condition, "copy = Optional.empty();"));
        assertThat(RuleTests.lines(misuse, safe)).isEmpty();
        assertThat(RuleTests.lines(misuse, changed)).hasSize(1);
        assertThat(RuleTests.lines(misuse, METHOD.formatted(TEST.formatted("!(" + condition + ")", "")))).hasSize(1);
    }

    @Test
    public void scopesStaticImportsAndRejectsAnUnrelatedUtility() {
        String code = METHOD.formatted(TEST.formatted("isEmpty(value)", ""));
        assertThat(RuleTests.lines(misuse, "import static org.springframework.util.ObjectUtils.isEmpty;\n" + code))
                .isEmpty();
        assertThat(RuleTests.lines(misuse, "import static custom.ObjectUtils.isEmpty;\n" + code)).hasSize(1);
        String shadow = code.replace("class QueueReader {", """
                class QueueReader {
                    private boolean isEmpty(Optional<?> any) { return false; }
                """);
        assertThat(RuleTests.lines(misuse, "import static org.springframework.util.ObjectUtils.*;\n" + shadow))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Optional.ofNullable(\"x\")", "Optional.of(\"x\").filter(s -> true)",
            "Optional.of(\"x\").map(s -> s)", "Optional.of(\"x\").map(java.util.function.Function.identity())"
    })
    public void knowsGuaranteedValueButNotFilterOrMapperWithUnknownResult(String source) {
        String body = "Optional<String> value = " + source + "; return value.get().length();";
        assertThat(RuleTests.lines(misuse, METHOD.formatted(body))).isEmpty();
        assertThat(RuleTests.lines(misuse, METHOD.formatted(body.replace(source, source + ".filter(x -> first)"))))
                .hasSize(1);
        assertThat(RuleTests.lines(misuse, METHOD.formatted(body.replace(source, source + ".map(x -> (String)null)"))))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Int", "Long", "Double"})
    public void objectUtilsDoesNotUnwrapSpecializedOptionals(String kind) {
        String body = """
                Optional%1$s value = Optional%1$s.empty();
                if (org.springframework.util.ObjectUtils.isEmpty(value)) { return 0; }
                return (int)value.getAs%1$s();
                """.formatted(kind);
        assertThat(lines(new EmptyOptionalAccessRule(), body)).containsExactly(7);
        assertThat(lines(new EmptyOptionalAccessRule(), body.replace("empty()", "of(42)"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<String> v=Collections.singletonList(null);|v.get(0)",
            "List<String> v=Collections.nCopies(3, null);|v.getLast()",
            "List<String> v=Arrays.asList(\"ok\", null);|v.get(1)",
            "List<String> v=new ArrayList<>(); v.add(null);|v.getFirst()",
            "Set<String> v=Collections.singleton(null);|v.iterator().next()",
            "String[] v={null, \"ok\"};|v[0]", "String[] v=new String[1];|v[0]",
            "Map<Integer,String> v=Collections.singletonMap(1,null);|v.get(1)",
            "Map<Integer,String> v=Collections.singletonMap(2,\"x\");|v.get(1)"
    })
    public void aNonEmptyContainerMayStillReturnNull(String item) {
        String value = item.substring(item.indexOf('|') + 1);
        String prefix = item.substring(0, item.indexOf('|'))
                + "\nif (org.springframework.util.ObjectUtils.isEmpty(v)) { return 0; }\n";
        assertThat(nulls(prefix + "return " + value + ".length();")).containsExactly(7);
        assertThat(nulls(prefix + "String text=" + value + "; return text == null ? 0 : text.length();")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.springframework.util.CollectionUtils.isEmpty(v)",
            "!org.apache.commons.collections4.CollectionUtils.isNotEmpty(v)",
            "org.apache.commons.lang3.ObjectUtils.isEmpty(v)"})
    public void infersZeroSizeOnlyInTheRightBranch(String condition) {
        String body = """
                List<String> v = first ? List.of("ready") : List.of();
                if (%s) { return v.get(0).length(); }
                return 0;
                """.formatted(condition);
        assertThat(lines(new IndexOutOfBoundsRule(), body)).containsExactly(6);
        assertThat(lines(new IndexOutOfBoundsRule(), body.replace(condition, "!(" + condition + ")"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.of((String)null).findFirst()", "Stream.of(\"x\").map(x -> (String)null).findAny()",
            "Arrays.asList(\"x\", null).stream().skip(1).findFirst()",
            "Arrays.asList(null, \"x\").stream().filter(Objects::isNull).findFirst()",
            "Collections.<String>singleton(null).stream().findAny()",
            "Collections.<String>nCopies(3, null).parallelStream().findAny()"
    })
    public void diagnosesSelectionBeforeTheOptionalIsCreated(String expression) {
        String body = "return " + expression + ".orElse(\"ok\").length();";
        assertThat(lines(new NullStreamSelectionRule(), body)).containsExactly(5);
        assertThat(nulls(body)).isEmpty();
        assertThat(lines(new NullStreamSelectionRule(),
                "try { " + body + " } catch (NullPointerException expected) { return 0; }")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.ofNullable((String)null).findFirst()",
            "Stream.of((String)null).filter(Objects::nonNull).findFirst()",
            "Stream.of(null, \"x\").unordered().findFirst()", "Stream.of(null, \"x\").findAny()",
            "Stream.of(\"x\", null).parallel().findFirst()"
    })
    public void doesNotGuaranteeWhichElementAnUnorderedStreamPicks(String expression) {
        assertThat(lines(new NullStreamSelectionRule(), "return " + expression + ".orElse(\"\").length();")).isEmpty();
    }

    @Test
    public void separatesAnyFromAllForBothArguments() {
        String body = """
                String a = first ? null : "x";
                String b = first ? "ok" : null;
                if (org.apache.commons.lang3.ObjectUtils.anyNotNull(a,b)) { return b.length(); }
                return 0;
                """;
        assertThat(nulls(body)).containsExactly(7);
        assertThat(nulls(body.replace("anyNotNull", "allNotNull"))).isEmpty();
        String text = body.replace("ObjectUtils.anyNotNull", "StringUtils.isNoneBlank");
        assertThat(nulls(text)).isEmpty();
        assertThat(nulls(text.replace("org.apache", "!org.apache").replace("isNoneBlank", "isAllBlank")))
                .containsExactly(7);
    }

    @Test
    public void knowsNonEmptyUnmodifiableFactoriesAndForgetsReassignedVariables() {
        String body = "List<String> values=Collections.singletonList(null); return values.get(0).length();";
        ListGetFirstWithoutCheckRule first = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(first, METHOD.formatted(body))).isEmpty();
        assertThat(RuleTests.lines(first, METHOD.formatted(body.replace("return", "values=List.of(); return"))))
                .hasSize(1);
        String singleton = "Set<String> values=Collections.singleton(null); return values.iterator().next().length();";
        assertThat(RuleTests.lines(new IteratorNextWithoutHasNextRule(), METHOD.formatted(singleton))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"v.isPresent() != false", "true == v.isPresent()", "v.isEmpty() == false"})
    public void preservesPrimitiveOptionalBranchThroughABooleanComparison(String predicate) {
        String body = """
                OptionalInt v=first ? OptionalInt.of(99) : OptionalInt.empty();
                return %s ? 0 : v.getAsInt();
                """;
        assertThat(lines(new EmptyOptionalAccessRule(), body.formatted(predicate))).containsExactly(6);
        assertThat(lines(new EmptyOptionalAccessRule(), body.formatted("!(" + predicate + ")"))).isEmpty();
    }

    @Test
    public void preservesKnownArraySizeInCopiesButNotAfterClear() {
        String body = """
                String[] items = {"hello", "world"};
                List<String> values = new ArrayList<>(Arrays.asList(items));
                return values.get(0).length();
                """;
        ListGetFirstWithoutCheckRule first = new ListGetFirstWithoutCheckRule();
        assertThat(RuleTests.lines(first, METHOD.formatted(body))).isEmpty();
        assertThat(RuleTests.lines(first, METHOD.formatted(body.replace("return values", "values.clear(); return values"))))
                .hasSize(1);
        assertThat(RuleTests.lines(first, METHOD.formatted(body.replace("\"hello\", \"world\"", "")))).hasSize(1);
    }
}
