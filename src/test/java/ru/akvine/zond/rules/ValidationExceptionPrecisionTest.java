package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ValidationExceptionPrecisionTest {
    @Test
    public void intentionalEnumTranslationMustNotHideAnyOtherWork() {
        String body = """
                enum Role { USER, ADMIN }
                class Validator {
                    public void validate(String text) {
                        try { Role.valueOf(text.toUpperCase()); }
                        catch (Exception ex) { throw new ValidationException("invalid role"); }
                        try { Role.valueOf(remote.read()); }
                        catch (Exception ex) { throw new ValidationException("invalid role"); }
                        try { Role.valueOf(text); save(text); }
                        catch (Exception ex) { throw new ValidationException("invalid role"); }
                        try { service.save(Role.valueOf(text)); }
                        catch (IllegalArgumentException ex) { throw new RuntimeException("save"); }
                        try { Role.valueOf(text); }
                        catch (Exception ex) { throw new IntegrationException("unexpected failure"); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), body)).containsExactly(7, 9, 11, 13);
    }

    @Test
    public void localEnumLookupMayBeTranslatedButAnUnknownLookupMayFailForOtherReasons() {
        String body = """
                enum Mode {
                    ON, OFF;
                    public static Mode from(String value) {
                        return switch (value.toLowerCase()) {
                            case "on" -> ON;
                            case "off" -> OFF;
                            default -> throw new UnsupportedOperationException(value);
                        };
                    }
                }
                class Validator {
                    public void validate(String text) {
                        try { Mode.from(text); }
                        catch (Exception ex) { throw new ValidationException(ex.getMessage()); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), body)).isEmpty();
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), body.replace("value.toLowerCase()", "gateway.resolve(value)")))
                .containsExactly(14);
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), body.replace("Mode.from(text)", "External.from(text)")))
                .containsExactly(14);
    }

    @Test
    public void enumParsingMayReadALocalPropertyButMustNotHideARemoteCall() {
        String body = """
                enum Role { USER, ADMIN }
                @Data class Form { private String role; }
                class Validator {
                    public void validate(Form form) {
                        try { Role.valueOf(form.getRole()); }
                        catch (IllegalArgumentException ex) { throw new ValidationException("invalid role"); }
                    }
                }
                """;
        LostExceptionCauseRule rule = new LostExceptionCauseRule();
        assertThat(RuleTests.lines(rule, body)).isEmpty();
        String explicit = body.replace("role; }", "role; public String getRole() { return this.role; } }");
        assertThat(RuleTests.lines(rule, explicit)).isEmpty();
        assertThat(RuleTests.lines(rule, explicit.replace("this.role", "gateway.read()"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, body.replace("@Data", "@Getter(AccessLevel.NONE)"))).containsExactly(6);
    }

    @Test
    public void aBroadNumericCatchStillReceivesSpecificAdvice() {
        String code = """
                class Parser {
                    public double parse(String text) {
                        try { return Double.parseDouble(text); }
                        catch (Exception ex) { throw new BadNumberException(ex.getMessage()); }
                    }
                }
                """;
        Violation report = RuleTests.check(new LostExceptionCauseRule(), code).getFirst();
        assertThat(report.confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(report.message()).contains("NumberFormatException");
    }
}
