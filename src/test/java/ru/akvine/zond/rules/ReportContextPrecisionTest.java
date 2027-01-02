package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.DuplicateStringLiteralRule;
import ru.akvine.zond.rules.concurrency.ThisEscapeInConstructorRule;
import ru.akvine.zond.rules.logical.ConstraintWithoutValidatedRule;
import ru.akvine.zond.rules.performance.MapperPerCallRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReportContextPrecisionTest {
    @Test
    public void handlerValidationDoesNotExemptOrdinaryComponentMethods() {
        String source = """
                @Component @interface Controller {}
                @Controller @interface WebPage {}
                @PostMapping @interface Save {}
                @WebPage class Page {
                    @Save public String create(@Valid Person person, Errors errors) { return ""; }
                    @GetMapping public void check(@PathVariable @Size(max=4) String id) {}
                    public void delegate(@NotBlank String id) {}
                }
                """;
        ConstraintWithoutValidatedRule rule = new ConstraintWithoutValidatedRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(7);
        assertThat(RuleTests.lines(rule, source.replace("@WebPage class Page", "@Service class Page"))).containsExactly(5);
    }

    @Test
    public void oneConcatenationIsOneRepeatedTemplateButDistinctCallsOnTheSameLineAreIndependent() {
        DuplicateStringLiteralRule rule = new DuplicateStringLiteralRule();
        String source = """
                class Example {
                    public void work(String id) {
                        run("long left part" + id + "long right part");
                        run("long left part" + id + "long right part");
                        run("long left part" + id + "long right part");
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3);
        assertThat(RuleTests.lines(rule, source.replace(" + id + ", "); run("))).containsExactly(3, 3);
        assertThat(RuleTests.lines(rule, "@ParameterizedTest @interface DbTest {}\n"
                + source.replace("public void work", "@DbTest public void work"))).isEmpty();
    }

    @Test
    public void constructorEscapeRequiresPublicationNotJustStoringBoundReferencesInAnOwnedHolder() {
        String code = """
                class Listener {
                    private final Hooks own;
                    private static final class Hooks {
                        private final Runnable ok;
                        private final Runnable error;
                        private Hooks(Runnable ok, Runnable error) {
                            this.ok = ok;
                            this.error = error;
                            %s
                        }
                    }
                    public Listener() { this.own = new Hooks(this::ok, this::error); }
                    public void ok() {}
                    public void error() {}
                }
                """;
        ThisEscapeInConstructorRule rule = new ThisEscapeInConstructorRule();
        assertThat(RuleTests.lines(rule, code.formatted(""))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("executor.submit(ok);"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.formatted("").replace("this.own =", "external.own ="))).hasSize(1);
    }

    @Test
    public void builderContractDoesNotHideUseWhileProcessingData() {
        String code = """
                import com.fasterxml.jackson.databind.ObjectMapper;
                class Builder {
                    boolean plain;
                    public <T extends ObjectMapper> T build() {
                        ObjectMapper mapper;
                        mapper = plain ? new ObjectMapper() : new ObjectMapper(factory);
                        configure(mapper);
                        return (T) mapper;
                    }
                    public void run(String[] rows) { %s }
                }
                """;
        MapperPerCallRule rule = new MapperPerCallRule();
        assertThat(RuleTests.lines(rule, code.formatted(""))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("for (String row : rows) { build(); }"))).isNotEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("").replace("configure(mapper);", "mapper.readTree(data);")))
                .isNotEmpty();
    }
}
