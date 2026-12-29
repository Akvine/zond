package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NestedDtoWithoutValidRule;
import ru.akvine.zond.rules.security.RequestBodyWithoutValidRule;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ValidationContractsPrecisionTest {
    private static final String ENDPOINT = """
            @RestController class Api {
                @PostMapping public void submit(%s @RequestBody Envelope input) {}
            }
            """;

    public List<Integer> lines(ProjectRule rule, String model, String trigger) {
        return RuleTests.checkProject(rule, Map.of("Api.java", model + ENDPOINT.formatted(trigger)))
                .stream().map(Violation::line).toList();
    }

    /** Проверяем оба конца одного пути. @Valid на входе запускает только достижимые ограничения. */
    @ParameterizedTest
    @ValueSource(strings = {
            "class Detail { @NotNull String value; }",
            "record Detail(@NotNull String value) {}",
            "class Detail { @NotNull public String getText() { return null; } }",
            "class Detail { List<@NotNull String> items; }",
            "class Base { @NotNull String text; } class Detail extends Base {}",
            "class Detail { @Valid Deep child; } record Deep(@NotBlank String id) {}",
            "@Constraint(validatedBy={}) @NotBlank @interface Required {} class Detail { @Required String code; }"
    })
    public void activeConstraintsDependOnCascadeAtEachSlot(String detail) {
        for (String[] pair : List.of(
                new String[]{"Detail", "@Valid Detail"},
                new String[]{"Detail[]", "@Valid Detail[]"},
                new String[]{"List<Detail>", "@Valid List<Detail>"},
                new String[]{"Optional<Detail>", "Optional<@Valid Detail>"},
                new String[]{"Map<@Valid String, Detail>", "@Valid Map<String, Detail>"},
                new String[]{"@Valid Map<Detail, String>", "Map<@Valid Detail, String>"},
                new String[]{"@Valid List<List<Detail>>", "List<List<@Valid Detail>>"},
                new String[]{"Map<String, @Valid List<Detail>>", "Map<String, List<@Valid Detail>>"})) {
            String missing = detail + "\nrecord Envelope(" + pair[0] + " data) {}\n";
            String present = detail + "\nrecord Envelope(" + pair[1] + " data) {}\n";
            assertThat(lines(new NestedDtoWithoutValidRule(), missing, "@Valid")).as(missing).containsExactly(2);
            assertThat(lines(new NestedDtoWithoutValidRule(), present, "@Valid")).as(present).isEmpty();
            assertThat(lines(new RequestBodyWithoutValidRule(), missing, "")).as(missing).isEmpty();
            assertThat(lines(new RequestBodyWithoutValidRule(), present, "")).as(present).containsExactly(4);
        }
    }

    @Test
    public void getterMustReadTheFieldAndValidateTheSameSlot() {
        String model = """
                record Detail(@NotNull String name) {}
                class Envelope {
                    private Detail data;
                    private Map<Detail, Detail> links;
                    @Valid public Detail getData() { return null; }
                    public Map<Detail, @Valid Detail> getLinks() { return links; }
                }
                """;
        assertThat(lines(new NestedDtoWithoutValidRule(), model, "@Valid")).containsExactly(3, 4);
        assertThat(lines(new NestedDtoWithoutValidRule(), model.replace("return null;", "return this.data;")
                .replace("public Map<Detail,", "public Map<@Valid Detail,"), "@Valid")).isEmpty();
    }

    @Test
    public void groupSelectionAndConversionDetermineWhichConstraintIsReachable() {
        String model = """
                interface Write {}
                interface Save extends Write {}
                record Detail(@NotBlank(groups = Write.class) String label) {}
                record Envelope(Detail data) {}
                """;
        assertThat(lines(new NestedDtoWithoutValidRule(), model, "@Valid")).isEmpty();
        assertThat(lines(new NestedDtoWithoutValidRule(), model, "@Validated(Save.class)")).containsExactly(4);
        String linked = model.replace("Detail data", "@Valid Detail data");
        assertThat(lines(new RequestBodyWithoutValidRule(), linked, "")).isEmpty();
        assertThat(lines(new RequestBodyWithoutValidRule(),
                linked.replace("@Valid", "@Valid @ConvertGroup(to = Save.class)"), "")).containsExactly(6);
    }

    @Test
    public void ignoreDocumentationStaticMembersAndUnrelatedValidationNames() {
        String model = """
                import org.jetbrains.annotations.NotNull;
                @interface ValidView {}
                @interface Size {}
                class Detail {
                    @Size @NotNull @ValidView String code;
                    @NotBlank static String shared;
                    @NotEmpty public String getPart(int index) { return ""; }
                }
                class Envelope { Detail data; }
                """;
        assertThat(lines(new NestedDtoWithoutValidRule(), model, "@Valid")).isEmpty();
        assertThat(lines(new RequestBodyWithoutValidRule(), model.replace("Detail data", "@Valid Detail data"), "")).isEmpty();
    }

    @Test
    public void mapWarningPointsToTheUnvalidatedPosition() {
        String model = """
                record Detail(@NotNull String value) {}
                record Envelope(@Valid Map<Detail, Detail> links) {}
                """;
        List<Violation> findings = RuleTests.checkProject(new NestedDtoWithoutValidRule(),
                Map.of("Api.java", model + ENDPOINT.formatted("@Valid")));
        assertThat(findings).singleElement().extracting(Violation::message).asString()
                .contains("@Valid к типу ключей Map").doesNotContain("без @Valid");
    }

    @Test
    public void ignoredNestedFieldDoesNotHideAnotherReferenceToTheSameType() {
        String model = """
                record Child(List<String> codes) {}
                class Envelope {
                    @JsonIgnore public Child local;
                    public Child submitted;
                }
                """;
        UnboundedRequestCollectionRule rule = new UnboundedRequestCollectionRule();
        assertThat(lines(rule, model, "@Valid")).containsExactly(1);
        assertThat(lines(rule, model.replace("public Child submitted", "@JsonIgnore public Child submitted"), "@Valid"))
                .isEmpty();
    }
}
