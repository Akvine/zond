package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

public class NumericGuardPrecisionTest {
    private static final String DTO = """
            class Form {
                private String amount;
                public String getAmount() { return this.amount; }
                public void setAmount(String value) { amount = value; }
            }
            """;
    private static final String FLOW = """
            class Api {
                private Check check;
                private Writer writer;
                public void submit(Form form, boolean enabled) {
                    check.validate(form);
                    writer.store(form);
                }
            }
            class Check {
                public void validate(Form form) {
                    verify(form.getAmount());
                }
                private void verify(String input) {
                    try {
                        Integer.parseInt(input);
                    } catch (NumberFormatException exception) {
                        throw new IllegalArgumentException(exception);
                    }
                }
            }
            class Writer {
                public int store(Form item) {
                    return Integer.parseInt(item.getAmount());
                }
            }
            """;
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    @Test
    public void recognizesPlainGettersLombokAndRecordsWithAllCallsChecked() {
        assertThat(scan(DTO + FLOW)).isEmpty();
        assertThat(scan("""
                import lombok.Data;
                @Data class Form { private String amount; }
                """ + FLOW)).isEmpty();
        assertThat(scan("record Form(String amount) {}\n" + FLOW.replace("getAmount()", "amount()"))).isEmpty();
        assertThat(scan(DTO + FLOW.replace("check.validate(form);", """
                Form alias = form;
                check.validate(alias);
                """))).isEmpty();
        assertThat(scan(DTO + FLOW.replace("check.validate(form);", """
                if (!enabled) { return; }
                check.validate(form);
                """))).isEmpty();
    }

    @Test
    public void refusesToAssumeThatAnArbitraryGetterOrAReferenceIsStable() {
        for (String source : List.of(
                FLOW,
                DTO.replace("return this.amount;", "return queue.poll();") + FLOW,
                DTO.replace("return this.amount;", "return compute();") + FLOW,
                DTO + FLOW.replace("writer.store(form);", "form.setAmount(\"bad\"); writer.store(form);"),
                DTO + FLOW.replace("writer.store(form);", "rewrite(form); writer.store(form);"),
                DTO + FLOW.replace("writer.store(form);", "Form alias = form; alias.setAmount(\"bad\"); writer.store(form);"),
                DTO + FLOW.replace("verify(form.getAmount());", "verify(form.getAmount()); form.setAmount(\"bad\");"),
                DTO + FLOW.replace("return Integer", "item.setAmount(\"bad\"); return Integer"),
                DTO + FLOW.replace("writer.store(form);", "form = another(); writer.store(form);"),
                DTO + FLOW.replace("writer.store(form);", "writer.store(other);"),
                DTO + FLOW.replace("writer.store(form);", "writer.store(form); stream.map(writer::store);"))) {
            assertThat(scan(source)).as(source).hasSize(1);
        }
    }

    @Test
    public void refusesToSuppressWhenValidationCanBeSkippedOrItsExceptionSwallowed() {
        for (String flow : List.of(
                FLOW.replace("check.validate(form);", "if (enabled) { check.validate(form); }"),
                FLOW.replace("check.validate(form);", "try { check.validate(form); } catch (Exception ex) { log(ex); }"),
                FLOW.replace("throw new IllegalArgumentException(exception);", "log(exception);"),
                FLOW.replace("throw new IllegalArgumentException(exception);", "if (skip()) { return; } throw exception;"),
                FLOW.replace("verify(form.getAmount());", "if (skip()) { return; } verify(form.getAmount());"),
                FLOW.replace("Integer.parseInt(input);", "if (enabled()) { Integer.parseInt(input); }"),
                FLOW.replace("verify(form.getAmount());", "try { verify(form.getAmount()); } catch (Exception ignored) {}"),
                FLOW.replace("check.validate(form);", "if (!enabled) { writer.store(form); return; } check.validate(form);"),
                FLOW.replace("public int store", "@Scheduled public int store"),
                FLOW.replace("public int store", "@Async public int store"),
                FLOW.replace("Integer.parseInt(input)", "Long.parseLong(input)"),
                FLOW.replace("Integer.parseInt(input)", "Integer.parseInt(input.trim())"))) {
            assertThat(scan(DTO + flow)).as(flow).hasSize(1);
        }
    }

    @Test
    public void followsImmutableStringsAndConstantSplitTransformations() {
        String source = """
                class Api {
                    public void importEntry(String row) {
                        check(row);
                        save(row);
                    }
                    private void check(String raw) {
                        String[] cols = raw.trim().split(",");
                        try { Double.parseDouble(cols[1]); }
                        catch (NumberFormatException ex) { throw new IllegalArgumentException(ex); }
                    }
                    private void save(String raw) {
                        String[] cols = raw.trim().split(",");
                        Double.parseDouble(cols[1]);
                    }
                }
                """;
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("Double.parseDouble(cols[1]);\n    }", "Double.parseDouble(cols[0]);\n    }"))).hasSize(1);
        assertThat(scan(source.replace("        Double.parseDouble(cols", "        cols[1] = external(); Double.parseDouble(cols"))).hasSize(1);
        assertThat(scan(source.replace("        Double.parseDouble(cols", "        mutate(cols); Double.parseDouble(cols"))).hasSize(1);
    }

    private List<Violation> scan(String source) {
        return RuleTests.check(rule, source);
    }

    @Test
    public void verifiesInheritedAccessorsAndAlsoHonorsAnOverridingMethod() {
        String base = """
                import lombok.Getter;
                @Getter class RequestBase {
                    private String session;
                    protected String amount;
                }
                """;
        String code = FLOW.replace("return Integer.parseInt(item.getAmount());", """
                writer.setSession(item.getSession());
                return Integer.parseInt(item.getAmount());
                """);
        assertThat(scan(base + "class Form extends RequestBase {}\n" + code)).isEmpty();
        assertThat(scan(base + """
                class Form extends RequestBase {
                    public String getSession() {
                        this.amount = "bad";
                        return super.getSession();
                    }
                }
                """ + code)).hasSize(1);
    }

    @Test
    public void excludesShadowedMethodsAndMutationHiddenInHelperCalls() {
        assertThat(scan(DTO + FLOW.replace("writer.store(form);", "notNull(form); writer.store(form);")
                .replace("class Api {", "class Api { private void notNull(Form value) { value.setAmount(\"bad\"); }")))
                .hasSize(1);
        assertThat(scan(DTO + FLOW.replace("Integer.parseInt(input);", "returnIfInvalid: { if (skip()) { break returnIfInvalid; } Integer.parseInt(input); }")))
                .hasSize(1);
    }

    @Test
    public void declinesToTrustAMutatedValidatorArrayEvenInTheSameMethod() {
        String code = """
                class Input {
                    public void use(String raw) {
                        String[] validated = raw.split(",");
                        validated[1] = "2";
                        try { Double.parseDouble(validated[1]); }
                        catch (NumberFormatException ex) { throw new IllegalArgumentException(ex); }
                        Double.parseDouble(raw.split(",")[1]);
                    }
                }
                """;
        assertThat(scan(code)).hasSize(1);
        assertThat(scan(code.replace("validated[1] = \"2\";", ""))).isEmpty();
    }
}
