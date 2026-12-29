package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.support.privacy.DiagnosticSources;
import ru.akvine.zond.rules.support.privacy.PersonalData;
import ru.akvine.zond.rules.support.privacy.PrivateText;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ContactContextPrecisionTest {
    @ParameterizedTest
    @ValueSource(strings = {"test.user@acme.internal", "test.user+orders@acme.internal",
            "test.user%40acme.internal", "test.user%2badmin%40acme%2Einternal", "test.user&#64;acme.internal",
            "test.user&#x40;acme.internal", "test.user&commat;acme.internal", "test.user\\u0040acme.internal",
            "test.user [at] acme [dot] internal", "test.user(at)acme(dot)internal",
            "\"test user\"@acme.internal", "user's.test@acme.internal", "пользователь+отдел@пример.рф"})
    public void preservesOffsetsOfEntireOriginalAddress(String input) {
        String wrapped = "prefix <" + input + "> tail";
        assertThat(PrivateText.mask(wrapped)).isEqualTo("prefix <" + PrivateText.MASK + "> tail");
        assertThat(DiagnosticSources.literal(wrapped).personal()).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"someone@example.net", "foo@domain.test", "name@.host", "foo%40example.com",
            "a@@b.internal", "name@domain", "git@server.internal:org/project.git", "ssh dev@node.internal uptime",
            "scp deploy@node.internal:build.jar .", "jdbc:oracle:thin:svc/key@host.internal:1521:DB",
            "https://service:mock@node.internal", "rsync -av ./dir deploy@node.internal:/srv",
            "someone@foo.example.org", "service@node.internal/path", "grpc://actor@access.internal:443",
            "support+queue@acme.internal", "no-reply+team@acme.internal"})
    public void distinguishesDocumentationServiceAndMachineAddresses(String input) {
        assertThat(DiagnosticSources.literal(input).personal()).isNull();
    }

    @Test
    public void redactsEncodedAndOrdinaryAddressesAcrossBuffersExactlyOnce() {
        String left = "x".repeat(65_529) + " ";
        String right = " user.suffix@unit.internal";
        String raw = left + "test.user%40service%2Einternal" + right;
        List<PersonalData.Address> found = new ArrayList<>();
        PersonalData.addresses(raw, found::add);
        assertThat(found).hasSize(2);
        assertThat(PrivateText.mask(raw)).isEqualTo(left + PrivateText.MASK + " " + PrivateText.MASK);
    }

    @ParameterizedTest
    @CsvSource({"microphone,phone", "headphone,customerPhone", "voicemail,customerEmail", "automobile,mobile",
            "finn,userInn", "maskedEmail,emailAddress", "span,userPan", "hashedCardNumber,cardNumber",
            "passportType,passportNumber", "phoneHash,msisdn", "telephoneType,telephone", "roomNumber,mobileNumber",
            "invoiceDate,dateOfBirth", "productName,personFullName", "sourceAddress,residentialAddress",
            "traceId,socialSecurityNumber", "passportHash,passportSeriesNumber", "smartphone,contactTelephone",
            "earphone,user_ssn", "timeSpan,client_pan", "portOfBirth,dob"})
    public void checksFieldMeaningWithoutMatchingPartsOfTechnicalWords(String safe, String personal) {
        String source = """
                class Use {
                    public void print(org.slf4j.Logger log, String %s, String %s) {
                        log.info(%s);
                        log.info(%s);
                    }
                }
                """.formatted(safe, personal, safe, personal);
        List<Violation> found = new ArrayList<>(RuleTests.check(new PersonalDataLoggingRule(), source));
        found.addAll(RuleTests.check(new SensitiveDataLoggingRule(), source));
        assertThat(found).extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void usesBirthDateTypeAndOmitsUnrelatedDate() {
        String source = """
                class Use {
                    public void print(org.slf4j.Logger log, java.time.LocalDate dateOfBirth, java.time.LocalDate dueDate) {
                        log.info("{}", dueDate);
                        log.info("{}", dateOfBirth);
                    }
                }
                """;
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(4);
    }
}
