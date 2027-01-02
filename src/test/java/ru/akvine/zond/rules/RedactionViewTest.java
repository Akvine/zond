package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class RedactionViewTest {
    private static final String MASK = """
            import org.slf4j.Logger;
            public class DisclosureProbe {
                private static final String HIDDEN = "***";
                public static String redact(String email) {
                    int split = email.indexOf('@');
                    if (split < %d) { return HIDDEN; }
                    return email.charAt(0) + HIDDEN + email.substring(split);
                }
                public static void run(Logger log, String email) {
                    log.info("{}", redact(email));
                }
            }
            """;

    public List<String> render(Path temp, int lowerBound) throws Exception {
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, MASK.formatted(lowerBound), (type, logger) -> {
            for (String value : List.of("a@example.invalid", "person@example.invalid", "incomplete")) {
                type.getMethod("run", org.slf4j.Logger.class, String.class).invoke(null, logger, value);
            }
        }, true);
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    public void aOneCharacterLocalPartIsReconstructibleUnlessItIsHidden(@TempDir Path temp) throws Exception {
        PersonalDataLoggingRule rule = new PersonalDataLoggingRule();
        assertThat(render(temp, 1)).containsExactly("a***@example.invalid", "p***@example.invalid", "***");
        assertThat(render(temp, 2)).containsExactly("***", "p***@example.invalid", "***");
        assertThat(RuleTests.check(rule, MASK.formatted(1))).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("одного символа");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(RuleTests.check(rule, MASK.formatted(2))).isEmpty();
    }

    @Test
    public void noSuppressionForReassignedOffsetsAdditionalFragmentsOrPasswords() {
        PersonalDataLoggingRule rule = new PersonalDataLoggingRule();
        String masked = MASK.formatted(2);
        assertThat(RuleTests.check(rule, masked.replace("return email.charAt", "split = 0; return email.charAt")))
                .hasSize(1);
        assertThat(RuleTests.check(rule, masked.replace("split);", "split) + email;"))).hasSize(1);
        assertThat(RuleTests.check(rule, masked.replace("email.indexOf('@')", "email.indexOf('.')"))).hasSize(1);
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(), masked.replace("email", "password"))).hasSize(1);
    }

    @Test
    public void anActiveViewAppliesToNestedAndRepeatedOutputsIncludingInheritedViews(@TempDir Path temp)
            throws Exception {
        GenericRenderingPrecisionTest.compareRun(temp, """
                import java.util.*;
                import org.slf4j.Logger;
                import com.fasterxml.jackson.annotation.JsonView;
                import tools.jackson.databind.*;
                import com.google.gson.Gson;
                public class DisclosureProbe {
                    public interface Public {}
                    public interface Support extends Public {}
                    public interface Admin extends Support {}
                    public record Account(@JsonView(Admin.class) String password, @JsonView(Support.class) String email,
                                          @JsonView(Public.class) String status) {}
                    public record Page(@JsonView(Public.class) List<Account> items) {}
                    public static void run(Logger log, ObjectMapper json, Gson codec,
                                           String password, String email, String status) {
                        Account row = new Account(password, email, status);
                        ObjectWriter support = json.writerWithView(Support.class);
                        log.info("{}", json.writerWithView(Public.class).writeValueAsString(row));
                        log.info("{}", support.writeValueAsString(row));
                        log.info("{}", json.writer().withView(Admin.class).writeValueAsString(row));
                        log.info("{}", json.writeValueAsString(row));
                        Page nested = new Page(List.of(row));
                        log.info("{}", json.writerWithView(Public.class).writeValueAsString(nested));
                        log.info("{}", support.writeValueAsString(nested));
                        log.info("{}", support.withView(Admin.class).writeValueAsString(nested));
                        log.info("{}", support.writeValueAsString(row));
                    }
                }
                """);
    }

    @Test
    public void viewOnTheGetterOverridesDefaultViewAndPreservesOrdinarySerialization(@TempDir Path temp)
            throws Exception {
        GenericRenderingPrecisionTest.compareRun(temp, """
                import org.slf4j.Logger;
                import com.fasterxml.jackson.annotation.*;
                import tools.jackson.databind.*;
                import com.google.gson.Gson;
                public class DisclosureProbe {
                    public interface Public {}
                    public interface Staff {}
                    public interface Finance {}
                    @JsonView(Staff.class)
                    public static class Contact {
                        private final String password;
                        public final String email;
                        public Contact(String password, String email) { this.password = password; this.email = email; }
                        @JsonView({Finance.class, Staff.class}) public String getPassword() { return password; }
                        @JsonView(Public.class) public String getName() { return "unclassified"; }
                    }
                    public static void run(Logger log, ObjectMapper json, Gson codec,
                                           String password, String email, String status) {
                        Contact data = new Contact(password, email);
                        log.info("{}", json.writerWithView(Public.class).writeValueAsString(data));
                        log.info("{}", json.writerWithView(Finance.class).writeValueAsString(data));
                        log.info("{}", json.writerWithView(Staff.class).writeValueAsString(data));
                        log.info("{}", json.writeValueAsString(data));
                    }
                }
                """);
    }
}
