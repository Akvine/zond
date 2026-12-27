package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.logical.LostOpenApiResponseFieldRule;
import ru.akvine.zond.rules.logical.NarrowedOpenApiRequestRule;
import ru.akvine.zond.rules.logical.NewRequiredOpenApiFieldRule;
import ru.akvine.zond.rules.logical.WidenedOpenApiResponseRule;
import ru.akvine.zond.rules.support.openapi.ApiDocument;
import ru.akvine.zond.rules.support.openapi.OpenApiBaseline;

import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class OpenApiCompatibilityPrecisionTest {
    private static final String PATH = "src/main/resources/api.yml";
    private static final String CONTRACT = """
            openapi: 3.1.1
            info: {title: Shop, version: "2"}
            paths:
              /order:
                put:
                  requestBody:
                    content:
                      application/json:
                        schema: %s
                  responses:
                    '200':
                      description: Order
                      content:
                        application/json:
                          schema: %s
            """;

    public static Stream<Arguments> domains() {
        return Stream.of(
                Arguments.of("{type: integer, exclusiveMinimum: -0.5, exclusiveMaximum: 7.625, multipleOf: 1.5, enum: [0]}",
                        "{type: integer, minimum: -3, maximum: 3.375}", false),
                Arguments.of("{type: integer, exclusiveMinimum: -0.5, exclusiveMaximum: 7.625, multipleOf: 1.5, enum: [0, 6]}",
                        "{type: integer, minimum: -3, maximum: 3.375}", true),
                Arguments.of("{type: integer, exclusiveMinimum: 0}",
                        "{type: integer, minimum: 1}", false),
                Arguments.of("{type: integer, minimum: 1.2}",
                        "{type: integer, minimum: 2}", false),
                Arguments.of("{type: integer, exclusiveMaximum: 4}",
                        "{type: integer, maximum: 3}", false),
                Arguments.of("{type: integer, maximum: 3.75}",
                        "{type: integer, maximum: 3}", false),
                Arguments.of("{type: integer, maximum: 3.75}",
                        "{type: integer, maximum: 2}", true),
                Arguments.of("{type: integer, multipleOf: 6}",
                        "{type: integer, multipleOf: 2}", false),
                Arguments.of("{type: integer, multipleOf: 2}",
                        "{type: integer, multipleOf: 6}", true),
                Arguments.of("{type: integer, multipleOf: 4}",
                        "{type: integer, multipleOf: 3}", true),
                Arguments.of("{type: integer}",
                        "{type: integer, multipleOf: 2}", true),
                Arguments.of("{type: integer, multipleOf: 5, maximum: 12}",
                        "{type: integer, maximum: 10}", false),
                Arguments.of("{type: integer, multipleOf: 3, minimum: 1}",
                        "{type: integer, minimum: 2}", false),
                Arguments.of("{type: integer, minimum: 1, maximum: 3}",
                        "{type: integer, enum: [1, 2, 3]}", false),
                Arguments.of("{type: integer, minimum: 1, maximum: 3}",
                        "{type: integer, enum: [1, 3]}", true),
                Arguments.of("{type: integer, enum: [1, 2]}",
                        "{type: integer, minimum: 2}", true),
                Arguments.of("{type: integer, enum: [1, 2]}",
                        "{type: integer, minimum: 1}", false),
                Arguments.of("{type: number, enum: [1, 2]}",
                        "{type: integer}", false),
                Arguments.of("{type: number, enum: [1, 2.5]}",
                        "{type: integer}", true),
                Arguments.of("{type: string, enum: [go, three]}",
                        "{type: string, maxLength: 4}", true),
                Arguments.of("{type: string, enum: [go, 😀]}",
                        "{type: string, maxLength: 2}", false),
                Arguments.of("{type: array, items: {type: string}}",
                        "{type: array, uniqueItems: true}", true),
                Arguments.of("{type: array, maxItems: 1, items: {type: string}}",
                        "{type: array, uniqueItems: true}", false),
                Arguments.of("{allOf: [{type: object, properties: {id: {type: integer}}}, {type: object, properties: {qty: {type: number}}}]}",
                        "{type: object, properties: {qty: {type: integer}}}", true),
                Arguments.of("{type: object, properties: {qty: {type: number}}}",
                        "{allOf: [{type: object}, {properties: {qty: {type: integer}}}]}", true),
                Arguments.of("{anyOf: [{type: string}, {type: 'null'}]}",
                        "{type: string}", true),
                Arguments.of("{type: string}",
                        "{oneOf: [{type: string}, {type: 'null'}]}", false),
                Arguments.of("{type: object, additionalProperties: {type: number}}",
                        "{type: object, additionalProperties: {type: integer}}", true),
                Arguments.of("{type: object, additionalProperties: true}",
                        "{type: object, additionalProperties: false}", true),
                Arguments.of("{type: object, additionalProperties: false}",
                        "{type: object, additionalProperties: true}", false),
                Arguments.of("{}",
                        "{type: integer}", true),
                Arguments.of("{type: boolean}",
                        "{type: boolean, enum: [true, false]}", false),
                Arguments.of("{type: boolean}",
                        "{type: boolean, enum: [false]}", true),
                Arguments.of("{type: number, multipleOf: 2}",
                        "{type: integer}", false),
                Arguments.of("{allOf: [{type: integer}, {minimum: 1}]}",
                        "{type: integer, minimum: 3}", true),
                Arguments.of("{allOf: [{minimum: 2}, {type: number}]}",
                        "{type: number}", false),
                Arguments.of("{type: number, exclusiveMinimum: -7.5, multipleOf: 2.5}",
                        "{type: number, minimum: -5}", false),
                Arguments.of("{type: integer, multipleOf: 1.5}",
                        "{type: integer, multipleOf: 3}", false),
                Arguments.of("{type: integer, multipleOf: 0.25}",
                        "{type: integer, multipleOf: 2}", true),
                Arguments.of("{type: number, multipleOf: 0.1, minimum: 0.2, exclusiveMaximum: 0.3}",
                        "{type: number, enum: [0.20]}", false),
                Arguments.of("{type: integer, minimum: -3, maximum: -2, multipleOf: 2}",
                        "{type: integer, multipleOf: 3}", true),
                Arguments.of("{type: integer, minimum: 0, maximum: 0}",
                        "{type: integer, multipleOf: 5}", false),
                Arguments.of("{type: integer, minimum: 2, maximum: 2}",
                        "{type: integer, multipleOf: 5}", true),
                Arguments.of("{type: integer, minimum: 100, maximum: 10000000000000000000000000000000}",
                        "{type: integer, enum: [100]}", true),
                Arguments.of("{type: number, enum: [1, 2.0], minimum: 2}",
                        "{type: integer, const: 2}", false),
                Arguments.of("{type: [number, string], const: 1}",
                        "{type: [number, string], const: '1'}", true),
                Arguments.of("{enum: [null]}",
                        "{const: 'null'}", true),
                Arguments.of("{enum: [0.25, 2, 1.0]}",
                        "{enum: [1, 2.0, 0.2500]}", false),
                Arguments.of("{type: string, maxLength: 0}",
                        "{type: string, const: ''}", false),
                Arguments.of("{type: string, minLength: 2, enum: [abc, a]}",
                        "{type: string, enum: [abc]}", false),
                Arguments.of("{type: array, maxItems: 0, items: {type: string}}",
                        "{type: array, items: {type: number}}", false),
                Arguments.of("{type: array}",
                        "{type: array, items: {type: number}}", true),
                Arguments.of("{type: object, required: [price]}",
                        "{type: object, minProperties: 1}", false),
                Arguments.of("{type: object, maxProperties: 0}",
                        "{type: object, additionalProperties: false}", false),
                Arguments.of("{type: object, properties: {qty: {type: number}}, additionalProperties: false}",
                        "{type: object, maxProperties: 1}", false),
                Arguments.of("{oneOf: [{type: string, enum: [ok]}, {type: 'null'}]}",
                        "{type: [string, 'null'], enum: [ok, null]}", false),
                Arguments.of("{oneOf: [{type: string, enum: [ok]}, {type: 'null'}]}",
                        "{type: [string, 'null'], enum: [ok]}", true),
                Arguments.of("{type: integer, exclusiveMinimum: 4, exclusiveMaximum: 5}",
                        "{type: integer, minimum: 10}", false),
                Arguments.of("{type: integer, multipleOf: 1e50000}",
                        "{type: integer, multipleOf: 2}", false),
                Arguments.of("{allOf: [{type: number, minimum: 1}, {minimum: 5}]}",
                        "{type: number, minimum: 5}", false),
                Arguments.of("{anyOf: [{type: string}, {type: number}]}",
                        "{type: number}", false));
    }

    @ParameterizedTest
    @MethodSource("domains")
    public void checksBothDirectionsOfDataTransfer(String sent, String accepted, boolean incompatible) {
        ScanContext context = change(CONTRACT.formatted(sent, accepted), CONTRACT.formatted(accepted, sent));
        int expected = incompatible ? 1 : 0;
        assertThat(new NarrowedOpenApiRequestRule().checkContext(context)).hasSize(expected);
        assertThat(new WidenedOpenApiResponseRule().checkContext(context)).hasSize(expected);
    }

    @Test
    public void respectsReadOnlyAndWriteOnlyWhenAnIntersectionChanges() {
        String schema = "{allOf: [{$ref: '#/components/schemas/Base'}, {type: object, required: [%s]}]}";
        String definitions = """
                components:
                  schemas:
                    Base:
                      type: object
                      properties:
                        id: {type: integer, readOnly: true}
                        secret: {type: string, writeOnly: true}
                        sku: {type: string}
                """;
        String complete = schema.formatted("sku, id, secret");
        String base = "{$ref: '#/components/schemas/Base'}";
        ScanContext context = change(CONTRACT.formatted(base, complete) + definitions,
                CONTRACT.formatted(complete, base) + definitions);
        assertThat(new NewRequiredOpenApiFieldRule().checkContext(context)).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.message()).doesNotContain(".id"));
        assertThat(new LostOpenApiResponseFieldRule().checkContext(context)).hasSize(2)
                .allSatisfy(issue -> assertThat(issue.message()).doesNotContain(".secret"));
    }

    @Test
    public void followsLocalLinksOnceAndDoesNotInterpretRemoteReferences() {
        String node = "{$ref: '#/components/schemas/Node'}";
        String definitions = """
                components:
                  schemas:
                    Node:
                      type: object
                      properties:
                        child: {$ref: '#/components/schemas/Node'}
                        price: {type: number}
                """;
        String original = CONTRACT.formatted(node, node) + definitions;
        NarrowedOpenApiRequestRule rule = new NarrowedOpenApiRequestRule();
        assertThat(rule.checkContext(change(original, original.replace("number", "integer"))))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains(".price"));
        String remote = CONTRACT.formatted("{$ref: 'external.yml#/Node'}", node) + definitions;
        assertThat(rule.checkContext(change(remote, original))).isEmpty();
        String recursive = original.replace("type: object", "allOf: [" + node + "]");
        assertThat(rule.checkContext(change(recursive, original))).isEmpty();
    }

    @Test
    public void distinguishesLegacyNullableAndBooleanExclusiveMinimumFromNumericBounds() {
        String optional = CONTRACT.formatted("{type: string, nullable: true}", "{}");
        String required = CONTRACT.formatted("{type: string}", "{}");
        NarrowedOpenApiRequestRule rule = new NarrowedOpenApiRequestRule();
        assertThat(rule.checkContext(change(optional, required))).isEmpty();
        assertThat(rule.checkContext(change(optional.replace("3.1.1", "3.0.4"), required))).hasSize(1);
        String positive = CONTRACT.formatted("{type: integer, minimum: 0, exclusiveMinimum: true}", "{}")
                .replace("3.1.1", "3.0.4");
        assertThat(rule.checkContext(change(positive, CONTRACT.formatted("{type: integer, minimum: 1}", "{}")))).isEmpty();
        assertThat(rule.checkContext(change(positive, CONTRACT.formatted("{type: integer, minimum: 2}", "{}")))).hasSize(1);
    }

    @Test
    public void ignoresAbsentBaselineAndDuplicateKeysInEitherDocument() {
        String original = CONTRACT.formatted("{type: number}", "{}");
        String updated = CONTRACT.formatted("{type: integer}", "{}");
        String duplicate = "paths: {}\n";
        NarrowedOpenApiRequestRule rule = new NarrowedOpenApiRequestRule();
        assertThat(rule.checkContext(sample("@@" + PATH + "\n" + updated))).isEmpty();
        assertThat(rule.checkContext(change(original + duplicate, updated))).isEmpty();
        assertThat(rule.checkContext(change(original, updated + duplicate))).isEmpty();
    }

    private ScanContext change(String before, String after) {
        ScanContext context = sample("@@" + PATH + "\n" + after);
        TextFile file = new TextFile(Path.of(PATH), before.lines().toList(), TextFileType.OPENAPI);
        OpenApiBaseline.attach(context, () -> Map.of(file.path(), ApiDocument.parse(file).orElseThrow()));
        return context;
    }
}
