package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveExceptionMessageRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.CONTACT;
import static ru.akvine.zond.rules.GenericRenderingPrecisionTest.SECRET;

public class TransformedPrivacyTest {
    public static final String PROGRAM = """
            import org.slf4j.Logger;
            import java.util.*;
            import static java.nio.charset.StandardCharsets.UTF_8;
            public class DisclosureProbe {
                public static String mask(String source, boolean full) {
                    if (full) { return source.replace(source, "***"); }
                    return source.substring(0);
                }
                public static void run(Logger log, String password, String email) {
                    %s
                }
            }
            """;

    public void verify(Path folder, String statements) throws Exception {
        String source = PROGRAM.formatted(statements);
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, String.class, String.class)
                        .invoke(null, logger, SECRET, CONTACT), true);
        GenericRenderingPrecisionTest.compare(source, events, EncodingDisclosurePrecisionTest::visible);
    }

    @Test
    public void hiddenTextAndEquivalentSlicesAgreeWithThePrintedMessages(@TempDir Path temp) throws Exception {
        verify(temp, """
                String key = password;
                log.info("{}", password.replace(key, "***"));
                log.info("{}", password.replace(key, email));
                log.info("{}", password.replace(email, "***"));
                log.info("{}", password.replaceAll("(?s)(.*)", "***"));
                log.info("{}", password.replaceAll("(?s)(.*)", "$1"));
                log.info("{}", email.repeat(0));
                log.info("{}", password.repeat(1));
                log.info("{}", mask(password, true));
                log.info("{}", mask(password, false));
                log.info("{}", email.substring(0));
                log.info("{}", password.substring(password.length()));
                log.info("{}", email.subSequence(0, email.length()));
                log.info("{}", password.substring(1, 1));
                log.info("{}", String.copyValueOf(email.toCharArray(), 0, 0));
                log.info("{}", new String(password.toCharArray(), 0, 0));
                log.info("{}", new String(Arrays.copyOfRange(password.getBytes(UTF_8), 3, 3), UTF_8));
                log.info("{}", new String(Arrays.copyOf(email.getBytes(UTF_8), 0), UTF_8));
                """);
    }

    @Test
    public void outputDestinationChangesOverTimeButTheWrittenLengthIsPublic(@TempDir Path temp) throws Exception {
        verify(temp, """
                byte[] destination = new byte[128];
                byte[] alias = destination;
                log.info("{}", new String(alias, UTF_8));
                int written = Base64.getEncoder().encode(password.getBytes(UTF_8), alias);
                log.info("{}", written);
                log.info("{}", new String(destination, 0, written, UTF_8));
                byte[] saved = destination.clone();
                Arrays.fill(alias, (byte) 0);
                log.info("{}", new String(destination, UTF_8));
                log.info("{}", new String(saved, UTF_8));
                System.arraycopy(email.getBytes(UTF_8), 0, destination, 0, email.length());
                log.info("{}", new String(alias, UTF_8));
                Arrays.fill(destination, 0, alias.length, (byte) 0);
                log.info("{}", new String(alias, UTF_8));
                int count = Base64.getDecoder().decode(Base64.getEncoder().encode(password.getBytes(UTF_8)), destination);
                log.info("{}", count);
                log.info("{}", new String(alias, 0, count, UTF_8));
                char[] chars = new char[64];
                email.getChars(0, email.length(), chars, 0);
                log.info("{}", String.valueOf(chars));
                Arrays.fill(chars, '*');
                log.info("{}", String.valueOf(chars));
                """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"password.substring(1)", "password.substring(0, 4)", "password.charAt(0)",
            "password.subSequence(1, password.length())", "password.replaceFirst(\".*\", \"***\")"})
    public void distinguishesPossibleFragmentsFromWholeValues(String value) {
        String source = PROGRAM.formatted("log.info(\"{}\", " + value + ");");
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(), source))
                .singleElement().satisfies(item -> assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.springframework.web.util.UriUtils.encode(password, UTF_8)",
            "org.springframework.web.util.UriUtils.encodeQueryParam(password, UTF_8)",
            "org.springframework.util.Base64Utils.encodeToUrlSafeString(password.getBytes(UTF_8))",
            "org.apache.commons.codec.binary.Hex.encodeHex(password.getBytes(UTF_8))",
            "org.apache.commons.codec.binary.Base64.encodeBase64URLSafeString(password.getBytes(UTF_8))",
            "java.util.HexFormat.of().formatHex(new StringBuilder(), password.getBytes(UTF_8))"})
    public void reversibleLibraryConversionsRetainTheCorrectArgument(String expression) {
        String source = PROGRAM.formatted("log.info(\"{}\", " + expression + ");");
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(), source)).hasSize(1);
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(),
                source.replace(expression, expression.replace("password", "mask(password, true)")))).isEmpty();
    }

    @Test
    public void anIncompleteOrConditionalEraseDoesNotClearTheWholeBuffer() {
        String source = PROGRAM.formatted("""
                byte[] buffer = password.getBytes(UTF_8);
                Arrays.fill(buffer, 0, 3, (byte) 0);
                if (email.isBlank()) { Arrays.fill(buffer, (byte) 0); }
                throw new IllegalArgumentException(new String(buffer, UTF_8));
                """);
        assertThat(RuleTests.check(new SensitiveExceptionMessageRule(), source)).hasSize(1);
    }
}
