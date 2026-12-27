package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.NullInCollectorRule;
import ru.akvine.zond.rules.logical.NullInImmutableCollectionRule;
import ru.akvine.zond.rules.logical.NullStreamSelectionRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;
import ru.akvine.zond.rules.logical.OptionalOfNullableRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NullContractPrecisionTest {
    private static final String METHOD = """
            import java.util.*;
            import java.util.stream.*;
            import static java.util.stream.Stream.of;
            class Invoice {
                public int price(boolean ready) {
                    %s
                }
            }
            """;

    private List<Integer> lines(Rule rule, String body) {
        return RuleTests.lines(rule, METHOD.formatted(body));
    }

    @Test
    public void verifiesJdkContractsForNullKeysSeparatelyFromValues() {
        assertThat(Stream.of("x").collect(Collectors.toMap(item -> (String) null, item -> item))).containsKey(null);
        assertThatThrownBy(() -> Stream.of("x").collect(Collectors.toConcurrentMap(item -> (String) null, item -> item)))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Stream.of("x").collect(Collectors.toUnmodifiableMap(item -> (String) null, item -> item)))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> List.copyOf(Collections.singletonList(null))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Map.copyOf(Collections.singletonMap("id", null))).isInstanceOf(NullPointerException.class);
    }

    @Test
    public void checksTheCurrentQueryResultAfterTheRepositoryHasBeenCalledAgain() {
        String body = """
                Optional<String> old = repository.find(1);
                Assertions.assertTrue(old.isPresent());
                String original = old.get();
                old = repository.find(1);
                Optional<String> other = repository.find(2);
                Assertions.assertTrue(other.isPresent());
                return old.get().length() + other.get().length();
                """;
        assertThat(lines(new OptionalMisuseRule(), body)).containsExactly(12);
        assertThat(lines(new OptionalMisuseRule(), body.replace("return old", "if (old.isEmpty()) { return 0; } return old")))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"x.isPresent() == false", "true != x.isPresent()", "false != x.isEmpty()"})
    public void propagatesBooleanComparisonsIntoTheCorrectBranch(String test) {
        String body = """
                Optional<String> x = ready ? Optional.of("x") : Optional.empty();
                Optional<String> y = x;
                if (%s) { return 0; }
                return y.get().length();
                """;
        assertThat(lines(new OptionalMisuseRule(), body.formatted(test))).isEmpty();
        assertThat(lines(new OptionalMisuseRule(), body.formatted("!(" + test + ")"))).containsExactly(9);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Collections.singletonList((String)null).getFirst()", "Optional.empty().orElse(null)",
            "(String)null", "ready ? null : \"x\"", "Map.of(1, \"x\").get(2)",
            "Collections.singletonMap(1,null).get(1)", "Stream.<String>empty().findAny().orElse(null)"
    })
    public void followsValuesIntoOfEvenWhenTheArgumentIsNotANullLiteral(String value) {
        String body = "return Optional.of(" + value + ").hashCode();";
        assertThat(lines(new OptionalOfNullableRule(), body)).containsExactly(6);
        assertThat(lines(new OptionalOfNullableRule(), body.replace("Optional.of(", "Optional.ofNullable("))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.<String>empty().findFirst()", "Stream.<String>empty().findAny()",
            "Stream.of(1).mapToInt(i -> i).findAny()", "codes.get(1)", "Optional.of(\"ready\").orElse(null)"
    })
    public void optionalResultsAndKnownEntriesAreNotNull(String value) {
        String body = "Map<Integer,String> codes=Map.of(1,\"x\"); return Optional.of(" + value + ").hashCode();";
        assertThat(lines(new OptionalOfNullableRule(), body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List.copyOf(Collections.singletonList((String)null))",
            "Set.copyOf(Collections.nCopies(3, (String)null))",
            "List.copyOf(new ArrayList<>(Arrays.asList((String)null, \"ok\")))",
            "Set.copyOf(Stream.of(\"x\", (String)null).toList())",
            "Map.copyOf(Collections.singletonMap((String)null,\"x\"))",
            "Map.copyOf(Collections.singletonMap(\"x\",(String)null))"
    })
    public void checksActualMembersAtTheTimeOfCopy(String factory) {
        String body = "return " + factory + ".size();";
        NullInImmutableCollectionRule rule = new NullInImmutableCollectionRule();
        assertThat(lines(rule, body)).containsExactly(6);
        assertThat(lines(rule, body.replace("(String)null", "\"valid\""))).isEmpty();
        assertThat(lines(rule, "try { " + body + " } catch (NullPointerException e) { return 0; }")).isEmpty();
    }

    @Test
    public void forgetsInitialNullAfterAssignmentOrMutation() {
        String body = """
                String key=null;
                Map<String,Integer> ids=Map.of("x", 1);
                key="x";
                return ids.containsKey(key) ? 1 : 0;
                """;
        NullInImmutableCollectionRule rule = new NullInImmutableCollectionRule();
        assertThat(lines(rule, body)).isEmpty();
        assertThat(lines(rule, body.replace("key=\"x\";", ""))).containsExactly(9);
        String copy = """
                List<String> entries = new ArrayList<>();
                entries.add(null);
                entries.set(0,"ok");
                return List.copyOf(entries).size();
                """;
        assertThat(lines(rule, copy)).isEmpty();
        assertThat(lines(rule, copy.replace("entries.set(0,\"ok\");", ""))).containsExactly(9);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "toMap(x -> \"id\", x -> x)", "toConcurrentMap(x -> \"id\", x -> x)",
            "toUnmodifiableMap(x -> x, x -> \"id\")", "groupingBy(x -> x)",
            "groupingByConcurrent(java.util.function.Function.identity())", "toUnmodifiableList()", "toUnmodifiableSet()"
    })
    public void tracksCollectorMappingsThroughIdentity(String collector) {
        String body = "return Stream.of((String)null).collect(Collectors." + collector + ").size();";
        NullInCollectorRule rule = new NullInCollectorRule();
        assertThat(lines(rule, body)).containsExactly(6);
        assertThat(lines(rule, body.replace(".collect", ".filter(Objects::nonNull).collect"))).isEmpty();
        assertThat(lines(rule, body.replace("(String)null", "\"x\""))).isEmpty();
    }

    @Test
    public void checksTheActualCollectorAndKeyContract() {
        String body = "return Stream.of(\"x\").collect(Collectors.toMap(x -> (String)null, x -> x)).size();";
        NullInCollectorRule rule = new NullInCollectorRule();
        assertThat(lines(rule, body)).isEmpty();
        assertThat(lines(rule, body.replace("toMap", "toConcurrentMap"))).hasSize(1);
        assertThat(lines(rule, body.replace("toMap", "toUnmodifiableMap"))).hasSize(1);
        assertThat(lines(rule, body.replace("Collectors.toMap", "Custom.toMap").replace("x -> x)", "x -> null)")))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.concat(Stream.of(\"x\"), Stream.of((String)null)).skip(1)",
            "Arrays.asList(\"x\",null).reversed().stream()",
            "Stream.of(\"x\", null).sorted(Comparator.nullsFirst(Comparator.naturalOrder()))",
            "Arrays.stream(input,1,2)", "of(\"x\",null).skip(1)"
    })
    public void modelsStreamOrderAndSubranges(String stream) {
        String body = "String[] input={\"x\",null}; return " + stream + ".findFirst().orElse(\"\").length();";
        NullStreamSelectionRule rule = new NullStreamSelectionRule();
        assertThat(lines(rule, body)).containsExactly(6);
        assertThat(lines(rule, body.replace(".findFirst()", ".filter(Objects::nonNull).findFirst()"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String[] a={\"x\"}; List<String> v=Arrays.asList(a); a[0]=null; return v.getFirst().length();",
            "String[] a={\"x\"}; List<String> v=Arrays.asList(a); v.set(0,null); return a[0].length();",
            "String[] a={null}; List<String> v=Arrays.asList(a); a=new String[]{\"y\"}; return v.get(0).length();",
            "List<String> a=Arrays.asList(\"x\",\"y\"); List<String> v=Collections.unmodifiableList(a);"
                    + " a.set(1,null); return v.getLast().length();"
    })
    public void arrayAndViewShareContentsButNotVariableAssignments(String body) {
        assertThat(lines(new AlwaysNullDereferenceRule(), body)).containsExactly(6);
        assertThat(lines(new AlwaysNullDereferenceRule(), body.replace("null", "\"ok\""))).isEmpty();
    }

    @Test
    public void aMutationByAnUnknownMethodDropsBothSnapshots() {
        String body = """
                String[] a = {null};
                List<String> view = Arrays.asList(a);
                change(a);
                return view.getFirst().length();
                """;
        assertThat(lines(new AlwaysNullDereferenceRule(), body)).isEmpty();
        assertThat(lines(new PossibleNullDereferenceRule(), body)).isEmpty();
        assertThat(lines(new AlwaysNullDereferenceRule(), body.replace("change(a);", "change(view);"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Map.of(1,\"x\")", "Collections.singletonMap(1,\"x\")", "new HashMap<>(Map.of(1,\"x\"))"})
    public void distinguishesPresentKeysThroughStreamOfNullable(String source) {
        String body = """
                Map<Integer,String> m = %s;
                return Stream.ofNullable(m.get(1)).findAny().get().length();
                """.formatted(source);
        assertThat(lines(new OptionalMisuseRule(), body)).isEmpty();
        assertThat(lines(new OptionalMisuseRule(), body.replace("get(1)", "get(9)"))).containsExactly(7);
        String wrapped = body.replace("Stream.ofNullable", "Optional.of").replace(".findAny()", "");
        assertThat(lines(new OptionalOfNullableRule(), wrapped)).isEmpty();
        if (source.startsWith("new ")) {
            assertThat(lines(new OptionalOfNullableRule(), wrapped.replace("return ", "m.clear(); return ")))
                    .containsExactly(7);
        }
    }

    @Test
    public void distinguishesMissingBodyFromZeroLengthVarargs() {
        assertThatThrownBy(() -> List.of((String[]) null)).isInstanceOf(NullPointerException.class);
        assertThat(List.of(new String[0])).isEmpty();
        String source = """
                import java.util.List;
                import org.springframework.lang.Nullable;
                class Client {
                    @Nullable public String[] body() { return null; }
                    public void direct() { List.of(body()); }
                    public void local() {
                        String[] result = body();
                        List.of(result);
                    }
                    public void checked() {
                        String[] result = body();
                        if (result == null) { return; }
                        List.of(result);
                    }
                    public void empty() { List.of(new String[0]); }
                }
                """;
        assertThat(RuleTests.lines(new NullInImmutableCollectionRule(), source)).containsExactly(5, 8);
    }
}
