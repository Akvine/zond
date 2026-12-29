package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RequestSizeConstraintsPrecisionTest {
    private static final String HANDLER = """
            import java.util.*;
            import jakarta.validation.*;
            import jakarta.validation.groups.*;
            import jakarta.validation.constraints.*;
            import org.springframework.web.bind.annotation.*;
            import org.springframework.validation.annotation.Validated;
            @RestController class Service {
                public interface Submit {}
                public interface Draft {}
                public interface Send extends Submit {}
                @GroupSequence({Draft.class, Send.class}) public interface Sequence {}
                %s
                @PostMapping public void submit(%s @RequestBody Envelope input) {}
            }
            """;
    private static final String COMPOSED = """
            @Constraint(validatedBy={}) @Size(max=2)
            public @interface ShortInput {
                @OverridesAttribute(constraint=Size.class, name="max")
                public int value() default 2;
                public String message() default "check";
                public Class<?>[] groups() default {};
                public Class<? extends Payload>[] payload() default {};
            }
            """;

    public static List<Violation> findings(String model, String trigger) {
        return RuleTests.check(new UnboundedRequestCollectionRule(), HANDLER.formatted(model, trigger));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<String>", "Set<Long>", "Deque<Integer>", "SortedSet<Integer>", "String[]", "Collection<Long>",
            "LinkedHashMap<String,String>", "HashMap<String,Object>", "Queue<Object>", "TreeSet<Integer>",
            "java.util.concurrent.ConcurrentMap<Integer,String>"
    })
    public void inspectsClassFieldsAndRecordComponents(String type) {
        for (String model : List.of("public record Envelope(%s " + type + " data) {}",
                "public static class Envelope { %s public " + type + " data; }")) {
            assertThat(findings(model.formatted("@Size(max = 3)"), "@Valid")).isEmpty();
            assertThat(findings(model.formatted("@Size(min = 1)"), "@Valid"))
                    .extracting(Violation::confidence).containsExactly(Confidence.PROBABLE);
            assertThat(findings(model.formatted("@Size(max = Integer.MAX_VALUE)"), "@Valid")).hasSize(1);
        }
    }

    @Test
    public void requiresARealMaximumOnTheCollectionRatherThanItsElements() {
        String model = """
                public static class Envelope {
                    public static final int CAP = Integer.MAX_VALUE;
                    @Size(max=CAP) public List<String> names;
                    public List<@Size(max=3) String> notes;
                    @Size.List({@Size(min=1), @Size(max=2)}) public List<String> lines;
                    @Size.List({@Size(min=1), @Size(min=2)}) public List<String> tags;
                    public byte[] content;
                }
                """;
        assertThat(findings(model, "@Valid")).extracting(Violation::message).hasSize(3)
                .allSatisfy(message -> assertThat(message).containsAnyOf("'names'", "'notes'", "'tags'"));
    }

    @Test
    public void requiresAGetterThatProjectsTheCheckedField() {
        String model = """
                public static class Envelope {
                    public List<String> items;
                    @Size(max = 5) public List<String> getItems() { return %s; }
                }
                """;
        assertThat(findings(model.formatted("this.items"), "@Valid")).isEmpty();
        assertThat(findings(model.formatted("Collections.unmodifiableList(items)"), "@Valid")).isEmpty();
        assertThat(findings(model.formatted("List.of()"), "@Valid")).hasSize(1);
        assertThat(findings(model.formatted("null"), "@Valid")).hasSize(1);
    }

    @Test
    public void resolvesComposedConstraintsAndTheEffectiveAttribute() {
        String input = "public record Envelope(%s List<String> items) {}";
        assertThat(findings(COMPOSED + input.formatted("@ShortInput"), "@Valid")).isEmpty();
        assertThat(findings(COMPOSED + input.formatted("@ShortInput(Integer.MAX_VALUE)"), "@Valid")).hasSize(1);
        String modified = COMPOSED.replace("default 2", "default Integer.MAX_VALUE");
        assertThat(findings(modified + input.formatted("@ShortInput"), "@Valid")).hasSize(1);
        assertThat(findings(modified + input.formatted("@ShortInput(2)"), "@Valid")).isEmpty();
    }

    @Test
    public void considersEveryPathIntoTheSameDtoAndValidationGroup() {
        String dto = "public record Envelope(@Size(max=2, groups=Submit.class) List<String> data) {}";
        assertThat(findings(dto, "@Valid")).hasSize(1);
        for (String group : List.of("Submit.class", "Send.class", "Sequence.class", "{Draft.class, Submit.class}")) {
            assertThat(findings(dto, "@Validated(" + group + ")")).as(group).isEmpty();
        }
        String second = "@PostMapping public void draft(@Validated(Draft.class) @RequestBody Envelope input) {}";
        assertThat(findings(dto + second, "@Validated(Submit.class)")).hasSize(1);
        assertThat(findings(dto + second, "@Validated(Draft.class)")).hasSize(1);
    }

    @Test
    public void followsGroupConversionAcrossComponentsAndInheritance() {
        String dto = """
                public record Envelope(@Valid @ConvertGroup(to=Submit.class) Lines lines) {}
                public static class Lines extends Base {}
                public static class Base { @Size(max=2, groups=Submit.class) public List<Long> ids; }
                """;
        assertThat(findings(dto, "@Valid")).isEmpty();
        assertThat(findings(dto.replace("to=Submit", "to=Draft"), "@Valid")).hasSize(1);
    }

    @Test
    public void respectsProjectTypesWithTheSameNames() {
        String shadow = "public @interface Size { public int max(); } ";
        assertThat(findings(shadow + "public record Envelope(@Size(max=1) List<String> ids) {}", "@Valid"))
                .hasSize(1);
        assertThat(findings("public static class List<T> {} public record Envelope(List<String> ids) {}", "@Valid"))
                .isEmpty();
        assertThat(findings("public static class List<T> {} public record Envelope(java.util.List<String> ids) {}",
                "@Valid")).hasSize(1);
    }
}
