package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.loaders.ScanInputs;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ConflictingOpenApiExamplesRule;
import ru.akvine.zond.rules.logical.DuplicateOpenApiKeyRule;
import ru.akvine.zond.rules.logical.DuplicateOpenApiOperationIdRule;
import ru.akvine.zond.rules.logical.DuplicateOpenApiParameterRule;
import ru.akvine.zond.rules.logical.EquivalentOpenApiPathsRule;
import ru.akvine.zond.rules.logical.InvalidOpenApiParameterContentRule;
import ru.akvine.zond.rules.logical.InvalidOpenApiParameterRule;
import ru.akvine.zond.rules.logical.InvalidOpenApiResponseCodeRule;
import ru.akvine.zond.rules.logical.MissingOpenApiPathParameterRule;
import ru.akvine.zond.rules.logical.MissingOpenApiResponseDescriptionRule;
import ru.akvine.zond.rules.logical.MissingOpenApiResponsesRule;
import ru.akvine.zond.rules.logical.UnresolvedOpenApiReferenceRule;
import ru.akvine.zond.rules.support.openapi.OpenApiDocuments;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class OpenApiSchemaPrecisionTest {
    private static final String HEAD = """
            @@contract.yml
            openapi: 3.0.4
            info: {title: Shop, version: "2"}
            paths:
              /orders/{order}:
                parameters:
                  - {name: order, in: path, required: true, schema: {type: string}}
                get:
                  operationId: find
                  responses:
                    '200': {description: OK}
            """;
    private static final String JSON = """
            {
              "info": {"version":"1","title":"Orders"},
              "paths": {
                "/orders/{id}": {
                  "get": {
                    "operationId": "find",
                    "responses": {"2XX":{"description":"OK"}}
                  }
                }
              },
              "openapi": "3.1.1"
            }
            """;

    @TempDir
    public Path folder;

    @Test
    public void readRealDocumentsAndIgnoreNestedVersionPropertiesAndOrdinaryJson() throws IOException {
        Path json = Files.writeString(folder.resolve("store.json"), JSON);
        Path yaml = Files.writeString(folder.resolve("order.YAML"), HEAD.substring(HEAD.indexOf('\n') + 1));
        Files.writeString(folder.resolve("metadata.json"), "{\"api\":{\"openapi\":\"3.0.0\"}}");
        Files.writeString(folder.resolve("array.json"), "[{\"openapi\":\"3.0.0\"}]");
        Files.writeString(folder.resolve("data.json"), "{ \"openapi\": \"service\" }");
        Files.writeString(folder.resolve("application.yml"), "openapi: 3.0.1");
        Files.writeString(folder.resolve("misc.yaml"), "clients:\n  openapi: 3.0.1");
        Files.writeString(folder.resolve("not-json.json"), "{invalid");
        FileSystemTextFileLoader loader = new FileSystemTextFileLoader();
        List<TextFile> files = loader.load(folder, file -> true);
        assertThat(files).extracting(TextFile::path).containsExactlyInAnyOrder(json, yaml);
        assertThat(files).allMatch(file -> file.type() == TextFileType.OPENAPI);
        assertThat(ScanInputs.forSnapshot(Path.of("v2/shop.json"))).isTrue();
        assertThat(ScanOptions.defaults().withSkippedKinds(Set.of(FileKind.OPENAPI)).scans(FileKind.OPENAPI))
                .isFalse();
        ScanContext context = new ScanContext(folder, List.of(), List.of(), files);
        assertThat(OpenApiDocuments.files(context)).hasSize(2).isSameAs(OpenApiDocuments.files(context));
        assertThat(new MissingOpenApiPathParameterRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.file()).isEqualTo(json);
            assertThat(issue.line()).isEqualTo(5);
        });
    }

    @Test
    public void reportRepeatedFieldsAtTheSecondLineInBothFormats() {
        DuplicateOpenApiKeyRule rule = new DuplicateOpenApiKeyRule();
        assertThat(rule.checkContext(sample("@@shop.json\n" + JSON.replace("\"find\",",
                "\"first\",\n        \"operationId\":\"find\",")))).singleElement()
                .extracting(Violation::line).isEqualTo(7);
        assertThat(rule.checkContext(sample(HEAD.replace("operationId: find",
                "operationId: old\n      operationId: find")))).singleElement()
                .extracting(Violation::line).isEqualTo(9);
    }

    @Test
    public void distinguishPathAndOperationListsAndKeepTheScopeOfTheMissingArgument() {
        String extra = """
                    post:
                      operationId: archive
                      responses:
                        '204': {description: Done}
                """;
        String document = HEAD + extra;
        MissingOpenApiPathParameterRule rule = new MissingOpenApiPathParameterRule();
        assertThat(rule.checkContext(sample(document))).isEmpty();
        assertThat(rule.checkContext(sample(document.replace("/orders/", "/{tenant}/orders/"))))
                .hasSize(2).allMatch(issue -> issue.message().contains("tenant"));
        String override = HEAD.replace("operationId: find", "parameters:\n"
                + "        - {name: order, in: path, required: true, schema: {type: integer}}");
        assertThat(new DuplicateOpenApiParameterRule().checkContext(sample(override))).isEmpty();
        assertThat(rule.checkContext(sample(override))).isEmpty();
        assertThat(rule.checkContext(sample(HEAD.replace("name: order", "name: product")))).singleElement()
                .extracting(Violation::message).asString().contains("order", "product");
    }

    @Test
    public void localReferencesAreResolvedWithoutOpeningFilesOrFollowingDataInsideExamples() {
        String template = HEAD.replace("{name: order, in: path, required: true, schema: {type: string}}",
                "{$ref: '#/components/parameters/Order'}") + """
                components:
                  parameters:
                    Order: {$ref: '#/components/parameters/Next'}
                    Next: {name: order, in: path, required: true, schema: {type: string}}
                  schemas:
                    Node:
                      properties:
                        child: {$ref: '#/components/schemas/Node'}
                      example: {$ref: '#/data'}
                """;
        MissingOpenApiPathParameterRule missing = new MissingOpenApiPathParameterRule();
        UnresolvedOpenApiReferenceRule reference = new UnresolvedOpenApiReferenceRule();
        assertThat(reference.checkContext(sample(template))).isEmpty();
        assertThat(missing.checkContext(sample(template))).isEmpty();
        String external = template.replace("#/components/parameters/Next", "elsewhere.yml#/Order");
        assertThat(missing.checkContext(sample(external))).isEmpty();
        assertThat(reference.checkContext(sample(external))).isEmpty();
        String cycle = template.replace("#/components/parameters/Next", "#/components/parameters/Order");
        assertThat(missing.checkContext(sample(cycle))).isEmpty();
        assertThat(reference.checkContext(sample(cycle))).isEmpty();
        String broken = template.replace("#/components/schemas/Node", "#/components/schemas/NoNode");
        assertThat(reference.checkContext(sample(broken))).hasSize(1);
    }

    @Test
    public void statusRangesAndVersionSpecificResponseObligations() {
        InvalidOpenApiResponseCodeRule code = new InvalidOpenApiResponseCodeRule();
        assertThat(code.checkContext(sample(HEAD.replace("200", "4XX")))).isEmpty();
        assertThat(code.checkContext(sample(HEAD.replace("200", "4xx")))).hasSize(1);
        String noResponses = HEAD.substring(0, HEAD.lastIndexOf("responses:"));
        MissingOpenApiResponsesRule responses = new MissingOpenApiResponsesRule();
        assertThat(responses.checkContext(sample(noResponses))).hasSize(1);
        assertThat(responses.checkContext(sample(noResponses.replace("3.0.4", "3.1.1")))).isEmpty();
        MissingOpenApiResponseDescriptionRule description = new MissingOpenApiResponseDescriptionRule();
        String unnamed = HEAD.replace("{description: OK}", "{}");
        assertThat(description.checkContext(sample(unnamed))).hasSize(1);
        assertThat(description.checkContext(sample(unnamed.replace("3.0.4", "3.2.0")))).isEmpty();
    }

    @Test
    public void distinguishLiteralsFromTemplatesAndCheckCaseSensitiveOperationNames() {
        String pair = HEAD + """
                  /orders/{code}:
                    post:
                      operationId: find
                      responses:
                        '202': {description: OK}
                """;
        EquivalentOpenApiPathsRule paths = new EquivalentOpenApiPathsRule();
        assertThat(paths.checkContext(sample(pair))).hasSize(1);
        assertThat(paths.checkContext(sample(pair.replace("{code}", "latest")))).isEmpty();
        DuplicateOpenApiOperationIdRule ids = new DuplicateOpenApiOperationIdRule();
        assertThat(ids.checkContext(sample(pair))).hasSize(1);
        assertThat(ids.checkContext(sample(pair.replaceFirst("find", "Find")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"3.0.4", "3.1.1", "3.2.0"})
    public void queryStringLocationFirstExistsIn32(String version) {
        String document = HEAD.replace("3.0.4", version).replace("in: path", "in: querystring");
        assertThat(new InvalidOpenApiParameterRule().checkContext(sample(document)))
                .hasSize(version.equals("3.2.0") ? 0 : 1);
    }

    @Test
    public void recognizesIndentedAndFlowStyleAtTheRootOnly() throws IOException {
        Path first = Files.writeString(folder.resolve("first.yaml"), "# Shop\n  info: {}\n  openapi: 3.1.1\n  paths: {}\n");
        Path second = Files.writeString(folder.resolve("second.yaml"), "{info: {}, openapi: 3.2.0, paths: {}}");
        Files.writeString(folder.resolve("nested.yml"), "# metadata\n  metadata:\n    openapi: 3.2.0\n");
        Files.writeString(folder.resolve("ordinary.yml"), "{name: x, nested: {openapi: 3.1.0}}");
        assertThat(new FileSystemTextFileLoader().load(folder, file -> true))
                .extracting(TextFile::path).containsExactlyInAnyOrder(first, second);
    }

    @Test
    public void inheritedQueryStringConflictsWithQueryParametersButAllowsOtherLocations() {
        String whole = "{name: all, in: querystring, content: {application/json: {schema: {type: object}}}}";
        String contract = HEAD.replace("3.0.4", "3.2.0").replace("/orders/{order}", "/orders")
                .replace("{name: order, in: path, required: true, schema: {type: string}}", whole)
                .replace("operationId: find", "parameters: [%s]");
        InvalidOpenApiParameterContentRule rule = new InvalidOpenApiParameterContentRule();
        String single = "{name: id, in: query, schema: {type: string}}";
        assertThat(rule.checkContext(sample(contract.formatted(single)))).hasSize(1);
        assertThat(rule.checkContext(sample(contract.formatted(whole.replace("all,", "other,"))))).hasSize(1);
        assertThat(rule.checkContext(sample(contract.formatted(single.replace("query", "header"))))).isEmpty();
        assertThat(rule.checkContext(sample(contract.formatted(whole)))).isEmpty();
    }

    @Test
    public void checksRequestExamplesEvenWhenResponsesAreOptional() {
        String operation = """
                @@spec.yaml
                openapi: 3.1.1
                info: {title: API, version: '2'}
                paths:
                  /orders:
                    post:
                      requestBody:
                        content:
                          application/json:
                            example: {id: 42}
                            examples: {first: {value: {id: 10}}}
                """;
        ConflictingOpenApiExamplesRule rule = new ConflictingOpenApiExamplesRule();
        assertThat(rule.checkContext(sample(operation))).hasSize(1);
        assertThat(rule.checkContext(sample(operation.replace("example: {id: 42}", "")))).isEmpty();
    }
}
