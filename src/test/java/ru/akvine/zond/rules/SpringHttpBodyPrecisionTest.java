package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.NullInImmutableCollectionRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringHttpBodyPrecisionTest {
    private static final String METHOD = """
            import java.util.*;
            import org.springframework.http.*;
            class Reply {
                public void parse(ResponseEntity<String> r, HttpEntity<String> s) {
                    %s
                }
            }
            """;

    public static List<Integer> problems(String body) {
        return dereferences(METHOD.formatted(body));
    }

    public static List<Integer> dereferences(String source) {
        List<Integer> result = new ArrayList<>(RuleTests.lines(new AlwaysNullDereferenceRule(), source));
        result.addAll(RuleTests.lines(new PossibleNullDereferenceRule(), source));
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (!r.hasBody()) { return; } r.getBody().length();",
            "if (s.hasBody()) { s.getBody().length(); }",
            "String v = r.getBody(); if (r.hasBody()) { v.length(); }",
            "String v = r.getBody(); if (v != null) { r.getBody().length(); }",
            "HttpEntity<String> a = r; if (a.hasBody()) { r.getBody().length(); }",
            "HttpEntity<String> a = r; if (r.hasBody()) { a.getBody().length(); }",
            "boolean ready = r.hasBody(); if (ready) { r.getBody().length(); }",
            "if (r.hasBody() && s.hasBody()) { r.getBody().length(); }",
            "if (!r.hasBody() || !s.hasBody()) { return; } r.getBody().length();",
            "if (Objects.nonNull(r.getBody())) { r.getBody().length(); }",
            "if (r.hasBody()) { r.getHeaders().size(); r.getBody().length(); }",
            "if (r.getBody() != null) { r.getBody().length(); }",
            "String v = r.getBody(); if (r.hasBody()) { r = ResponseEntity.noContent().build(); v.length(); }"
    })
    public void honorsGuardsBoundToTheSameEntityAndSnapshots(String body) {
        assertThat(problems(body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "r.getBody().length();",
            "if (!r.hasBody()) { r.getBody().length(); }",
            "if (r.hasBody()) { return; } r.getBody().length();",
            "if (s.hasBody()) { r.getBody().length(); }",
            "if (r.hasBody() || s.hasBody()) { r.getBody().length(); }",
            "if (!r.hasBody() && !s.hasBody()) { return; } r.getBody().length();",
            "if (r.hasBody()) { r = ResponseEntity.noContent().build(); r.getBody().length(); }",
            "if (r.getStatusCode().is2xxSuccessful()) { r.getBody().length(); }",
            "String v = r.getBody(); if (r.hasBody()) { v = s.getBody(); v.length(); }",
            "boolean ready = r.hasBody(); if (!ready) { r.getBody().length(); }",
            "if (r.getHeaders() != null) { r.getBody().length(); }"
    })
    public void reportsMissingBodiesAndStaleChecks(String body) {
        assertThat(problems(body)).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "new HttpEntity<>(\"ok\")",
            "new HttpEntity<>(\"ok\", new HttpHeaders())",
            "new ResponseEntity<>(\"ok\", HttpStatus.CREATED)",
            "ResponseEntity.ofNullable(\"ok\")",
            "ResponseEntity.ok(\"ok\")",
            "ResponseEntity.of(Optional.of(\"ok\"))",
            "ResponseEntity.status(HttpStatus.OK).body(\"ok\")",
            "ResponseEntity.accepted().header(\"X-Trace\", \"sample\").body(\"ok\")"
    })
    public void knowsWhichFactoriesSupplyABody(String source) {
        assertThat(problems("HttpEntity<String> v = " + source + "; v.getBody().length();")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "new HttpEntity<>((String) null)",
            "new HttpEntity<>(new HttpHeaders())",
            "new ResponseEntity<>(HttpStatus.OK)",
            "new ResponseEntity<>(new HttpHeaders(), HttpStatus.OK)",
            "ResponseEntity.ofNullable((String)null)",
            "ResponseEntity.ok((String)null)",
            "ResponseEntity.<String>of(Optional.empty())",
            "ResponseEntity.status(HttpStatus.OK).build()",
            "ResponseEntity.notFound().build()",
            "ResponseEntity.noContent().build()",
            "ResponseEntity.accepted().header(\"X-Trace\", \"sample\").build()"
    })
    public void distinguishesProvenAbsenceFromAnUnknownResponse(String source) {
        String body = "HttpEntity<String> v = " + source + "; v.getBody().length();";
        assertThat(RuleTests.lines(new AlwaysNullDereferenceRule(), METHOD.formatted(body))).containsExactly(5);
    }

    @Test
    public void guardsResponseArrayBeforePassingItToAnImmutableFactory() {
        String method = METHOD.replace("ResponseEntity<String>", "ResponseEntity<String[]>");
        Rule rule = new NullInImmutableCollectionRule();
        assertThat(RuleTests.lines(rule, method.formatted("List.of(r.getBody());"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, method.formatted("if (r.hasBody()) { List.of(r.getBody()); }"))).isEmpty();
        assertThat(RuleTests.lines(rule, method.formatted("if (s.hasBody()) { List.of(r.getBody()); }")))
                .containsExactly(5);
    }

    @Test
    public void ignoresUnrelatedApisAndClassesShadowingSpring() {
        String source = """
                import sample.ResponseEntity;
                class Invoice {
                    public void print(ResponseEntity<String> value) {
                        value.getBody().length();
                    }
                }
                """;
        assertThat(dereferences(source)).isEmpty();
        assertThat(dereferences(source.replace("import sample.ResponseEntity;",
                "class ResponseEntity<T> { public T getBody() { throw new UnsupportedOperationException(); } }")))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String v = r.getBody(); if (r.getBody() != null) { v.length(); }",
            "String v = r.getBody(); String w = r.getBody(); if (w != null) { v.length(); }",
            "HttpEntity<String> old = r; boolean ready = r.hasBody(); r = ResponseEntity.noContent().build(); "
                    + "if (ready) { old.getBody().length(); }",
            "boolean empty = !r.hasBody(); if (!empty) { r.getBody().length(); }",
            "boolean ready = r.hasBody(); boolean copy = ready; if (copy) { r.getBody().length(); }",
            "if (Optional.ofNullable(r.getBody()).isPresent()) { r.getBody().length(); }",
            "Optional<String> body = Optional.ofNullable(r.getBody()); if (!body.isEmpty()) { r.getBody().length(); }",
            "String v = r.getBody(); if (Optional.ofNullable(v).isPresent()) { r.getBody().length(); }"
    })
    public void followsOptionalAndBooleanEvidenceToTheSameSnapshot(String body) {
        assertThat(problems(body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String v = r.getBody(); if (r.getBody() == null) { v.length(); }",
            "String v = r.getBody(); String w = r.getBody(); if (w == null) { v.length(); }",
            "HttpEntity<String> old = r; boolean ready = r.hasBody(); r = ResponseEntity.noContent().build(); "
                    + "if (ready) { r.getBody().length(); }",
            "boolean empty = !r.hasBody(); if (empty) { r.getBody().length(); }",
            "boolean ready = r.hasBody(); boolean copy = ready; if (!copy) { r.getBody().length(); }",
            "if (Optional.ofNullable(r.getBody()).isEmpty()) { r.getBody().length(); }",
            "Optional<String> body = Optional.ofNullable(r.getBody()); if (body.isEmpty()) { r.getBody().length(); }",
            "String v = r.getBody(); v = \"x\"; if (Optional.ofNullable(v).isPresent()) { r.getBody().length(); }",
            "boolean ready = r.hasBody(); ready = true; if (ready) { r.getBody().length(); }",
            "Optional<String> part = Optional.ofNullable(r.getBody()); part = Optional.of(\"safe\"); "
                    + "if (part.isPresent()) { r.getBody().length(); }"
    })
    public void doesNotTransferEvidenceAcrossReplacements(String body) {
        assertThat(problems(body)).containsExactly(5);
    }

    @Test
    public void successfulHttpStatusDoesNotGuaranteeASavedResponseBody() {
        String body = """
                String response = r.getBody();
                if (r.getStatusCode().is2xxSuccessful()) {
                    response.length();
                }
                """;
        assertThat(problems(body)).containsExactly(7);
        assertThat(problems(body.replace("if (r.getStatusCode()", "if (r.hasBody() && r.getStatusCode()")))
                .isEmpty();
    }
}
