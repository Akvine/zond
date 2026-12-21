package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.ExceptionMessageToClientRule;
import ru.akvine.zond.rules.security.SecretInToStringRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ResponseAndRepresentationPrecisionTest {
    @Test
    public void repeatedArgumentIsOneFindingButSeparateReturnsAreIndependent() {
        String code = """
                class Advice {
                    @ExceptionHandler
                    public Object handle(Exception error) {
                        if (missing()) { return new ErrorResponse(error.getMessage(), error.getMessage()); }
                        if (other()) { return format(error.getMessage(), error.getMessage()); }
                        return new ResponseStatusException(500, error.getLocalizedMessage());
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new ExceptionMessageToClientRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 5, 6);
        assertThat(findings.getLast().message()).contains("ResponseStatusException", "конфигурации");
    }

    @Test
    public void negationAndDisjunctionDoNotEstablishTheBusinessExceptionType() {
        String code = """
                class BusinessException extends RuntimeException {}
                class Advice {
                    @ExceptionHandler
                    public Object handle(Exception ex) {
                        if (!(ex instanceof BusinessException)) { return format(ex.getMessage()); }
                        return format(ex.getMessage());
                    }
                    @ExceptionHandler
                    public Object second(Exception ex) {
                        if (ex instanceof BusinessException || external()) { return format(ex.getMessage()); }
                        return "other";
                    }
                }
                """;
        assertThat(RuleTests.lines(new ExceptionMessageToClientRule(), code)).containsExactly(5, 10);
    }

    @Test
    public void nestedDtoExcludesOnlyExplicitlyProtectedMembers() {
        String code = """
                @Data class Credentials {
                    private String login;
                    @lombok.ToString.Exclude private String password;
                }
                @Data class Form {
                    private Credentials credentials;
                }
                """;
        SecretInToStringRule rule = new SecretInToStringRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("@lombok.ToString.Exclude", "@ToStringExclude")))
                .containsExactly(3, 6);
        assertThat(RuleTests.lines(rule, code.replace("private String login;", "private String token;")))
                .containsExactly(2, 6);
        assertThat(RuleTests.lines(rule, code.replace("private String login;",
                "@ToString.Include public String getValue() { return password; }"))).containsExactly(3, 6);
    }

    @Test
    public void shadowedNamesAndOverloadsCannotReplaceTheActualToStringMethod() {
        String code = """
                class A {
                    private String token;
                    public String toString() { String token = "redacted"; return token; }
                }
                @Data class B {
                    private String token;
                    public String toString(boolean brief) { return ""; }
                }
                class C {
                    private String password;
                    public String toString() { return this.password; }
                }
                @other.Data class D { private String token; }
                """;
        assertThat(RuleTests.lines(new SecretInToStringRule(), code)).containsExactly(6, 10);
    }
}
