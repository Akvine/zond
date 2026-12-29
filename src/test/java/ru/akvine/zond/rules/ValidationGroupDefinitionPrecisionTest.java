package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ValidationGroupDefinitionRule;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ValidationGroupDefinitionPrecisionTest {
    private final ValidationGroupDefinitionRule rule = new ValidationGroupDefinitionRule();

    @Test
    public void classSequencesMustContainTheBeanWhileInterfacesMayComposeOtherGroups() {
        String code = """
                import jakarta.validation.GroupSequence;
                import jakarta.validation.groups.Default;
                interface Submit {}
                @GroupSequence({Default.class, Submit.class}) interface Final {}
                @GroupSequence({Final.class}) class First {}
                @GroupSequence({Second.class, Default.class}) record Second(String name) {}
                @GroupSequence({Third.class, Final.class}) class Third {}
                @GroupSequence({}) class Empty {}
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(5, 6);
    }

    @Test
    public void followsCyclesByDeclarationWithoutConfusingSharedGroupOrEqualNames() {
        String cyclic = """
                package api;
                import jakarta.validation.GroupSequence;
                @GroupSequence({Second.class}) interface First {}
                @GroupSequence({Third.class}) interface Second {}
                @GroupSequence({First.class}) interface Third {}
                """;
        String other = """
                package other;
                import jakarta.validation.GroupSequence;
                interface Step {}
                @GroupSequence(Step.class) interface First {}
                @GroupSequence(Step.class) interface Second {}
                @GroupSequence({First.class, Second.class}) interface Third {}
                """;
        assertThat(RuleTests.project(Map.of("api/Steps.java", cyclic, "other/Steps.java", other))
                .stream().flatMap(source -> rule.check(source).stream())).singleElement().extracting(Violation::message).asString().contains("Цикл");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Envelope { %s Detail data; }",
            "record Envelope(%s Detail detail) {}",
            "class Envelope { %s Detail getValue() { return new Detail(); } }",
            "class Envelope { public List<%s Detail> values; }",
            "class Envelope { Map<%s Detail, Detail> values; }",
            "class Envelope { Map<String, %s Detail> values; }",
            "class Envelope { Optional<%s Detail> value; }",
            "class Envelope { %s List<Detail> values; }",
            "class Envelope { public Envelope(%s Detail value) {} }",
            "class Envelope { public void accept(%s Detail value) {} }",
            "class Envelope { %s public Detail load(int index) { return null; } }"
    })
    public void conversionsBelongToTheirOwnCascadingElement(String envelope) {
        String model = """
                import jakarta.validation.*;
                import jakarta.validation.groups.*;
                import java.util.*;
                interface Submit {}
                interface Draft {}
                @GroupSequence({Draft.class, Submit.class}) interface Sequence {}
                class Detail {}
                """ + envelope;
        String first = "@ConvertGroup(to = Draft.class)";
        String second = "@ConvertGroup(from = Draft.class, to = Submit.class)";
        String same = "@ConvertGroup(from = Default.class, to = Submit.class)";
        String group = "@ConvertGroup(from = Sequence.class, to = Submit.class)";
        for (String invalid : List.of(first, "@Valid " + first + " " + same,
                "@Valid @ConvertGroup.List({" + first + "," + same + "})", "@Valid " + group)) {
            assertThat(RuleTests.lines(rule, model.formatted(invalid))).as(invalid).containsExactly(8);
        }
        for (String valid : List.of("@Valid " + first, "@Valid " + first + " " + second,
                "@Valid @ConvertGroup.List({" + first + "," + second + "})",
                "@Valid @ConvertGroup(to = Sequence.class)")) {
            assertThat(RuleTests.lines(rule, model.formatted(valid))).as(valid).isEmpty();
        }
    }

    @Test
    public void skipsNamesakesOutsideBeanValidation() {
        String code = """
                import other.GroupSequence;
                import other.ConvertGroup;
                @GroupSequence(Other.class)
                class Input { @ConvertGroup(to = Other.class) String name; }
                """;
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        String local = """
                @interface GroupSequence { Class<?> value(); }
                @interface ConvertGroup { Class<?> to(); }
                @GroupSequence(Other.class)
                class Input { @ConvertGroup(to = Other.class) String name; }
                """;
        assertThat(RuleTests.lines(rule, local)).isEmpty();
    }

    public List<Integer> missingLimits(String dto, String group) {
        String source = """
                interface Write {}
                interface Update {}
                %s
                @RestController class Api {
                    @PostMapping public void submit(@Validated(%s.class) @RequestBody Envelope input) {}
                }
                """.formatted(dto, group);
        return RuleTests.lines(new UnboundedRequestCollectionRule(), source);
    }

    @Test
    public void defaultGroupRedefinitionIsLocalAndDoesNotCascadeToChild() {
        String field = "@Size(max = 5, groups = Write.class) List<String> rows";
        String local = "@GroupSequence({Envelope.class, Write.class}) record Envelope(" + field + ") {}";
        assertThat(missingLimits(local, "Default")).isEmpty();
        assertThat(missingLimits(local, "Update")).containsExactly(3);
        String nested = local.replace(field, "@Valid Detail detail") + " record Detail(" + field + ") {}";
        assertThat(missingLimits(nested, "Default")).containsExactly(3);
        assertThat(missingLimits(nested.replace("record Detail", "@GroupSequence({Detail.class, Write.class}) record Detail"),
                "Default")).isEmpty();
    }

    @Test
    public void repeatableConversionsAreAppliedInParallelAndGetterCanSupplyTheConversion() {
        String conversions = "@ConvertGroup(to = Update.class) @ConvertGroup(from = Update.class, to = Write.class)";
        String model = "class Detail { @Size(max = 5, groups = Write.class) List<String> rows; } "
                + "class Envelope { Detail child; @Valid " + conversions
                + " public Detail getChild() { return this.child; } }";
        assertThat(missingLimits(model, "Update")).isEmpty();
        assertThat(missingLimits(model, "Default")).containsExactly(3);
        assertThat(missingLimits(model.replace("this.child", "null"), "Update")).containsExactly(3);
    }

    @Test
    public void inheritedConstraintsIncludeImplicitInterfaceGroupAndRequireRealProjection() {
        String model = "interface Shape { @Size(max=3) List<String> getRows(); } "
                + "class Envelope implements Shape { List<String> rows; public List<String> getRows(){return rows;} }";
        assertThat(missingLimits(model, "Default")).isEmpty();
        assertThat(missingLimits(model, "Shape")).isEmpty();
        assertThat(missingLimits(model, "Update")).containsExactly(3);
        assertThat(missingLimits(model.replace("return rows;", "return null;"), "Default")).containsExactly(3);
    }
}
