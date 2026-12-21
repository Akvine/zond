package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CaseWithoutLocaleRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class LocaleContextPrecisionTest {
    @Test
    public void acceptedEnumNamesMustAllBeNeutral() {
        Map<String, String> files = Map.of("Formats.java", """
                package model;
                public enum Formats { CSV, XLSX }
                """, "Convert.java", """
                package app;
                import model.Formats;
                enum Upload { AUDIO, VIDEO }
                class Convert {
                    public void run(String value, Formats format, Upload upload) {
                        save(Formats.valueOf(value.toUpperCase()));
                        save(Upload.valueOf(value.toUpperCase()));
                        save(format.name().toLowerCase());
                        save(upload.name().toLowerCase());
                        save(Unknown.valueOf(value.toUpperCase()));
                    }
                }
                """);
        CaseWithoutLocaleRule rule = new CaseWithoutLocaleRule();
        assertThat(RuleTests.project(files).stream().flatMap(file -> rule.check(file).stream()))
                .extracting(Violation::line).containsExactly(7, 9, 10);
    }

    @Test
    public void enumLocalLookupAndAProjectedTimeUnitInitialAreStable() {
        String code = """
                import java.util.concurrent.TimeUnit;
                enum Mode {
                    PAUSE, START;
                    public static Mode parse(String value) { return valueOf(value.toUpperCase()); }
                    public void show(TimeUnit time) {
                        log(time.name().substring(0, 1).toLowerCase());
                        log(time.name().toLowerCase());
                    }
                }
                """;
        assertThat(RuleTests.lines(new CaseWithoutLocaleRule(), code)).containsExactly(7);
    }

    @Test
    public void sourceAndAcceptedAlphabetAreIndependentProofs() {
        String code = """
                import java.util.UUID;
                import java.util.regex.Pattern;
                class Codes {
                    private static final Pattern HEX = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}$");
                    private static final Pattern WORD = Pattern.compile("^[a-z]+$");
                    public void parse(String input) {
                        test(HEX.matcher(input.toLowerCase()).matches());
                        test(WORD.matcher(input.toLowerCase()).matches());
                        test(HEX.matcher(input.toLowerCase()).find());
                        save(UUID.randomUUID().toString().replaceAll("-", "").toUpperCase());
                        save(UUID.randomUUID().toString().replace("-", "i").toUpperCase());
                    }
                }
                """;
        assertThat(RuleTests.lines(new CaseWithoutLocaleRule(), code)).containsExactly(8, 9, 11);
    }

    @Test
    public void addressPartIsNeutralUntilTheArrayMayBeModified() {
        String code = """
                import com.google.common.net.InetAddresses;
                class Host {
                    public String first(String ip) {
                        String[] parts = InetAddresses.forString(ip).getHostAddress().split(":");
                        return parts[0].toLowerCase();
                    }
                    public String changed(String ip) {
                        String[] parts = InetAddresses.forString(ip).getHostAddress().split(":");
                        parts[0] = read();
                        return parts[0].toLowerCase();
                    }
                }
                """;
        assertThat(RuleTests.lines(new CaseWithoutLocaleRule(), code)).containsExactly(10);
    }

    @Test
    public void repeatedReceiverIsReportedOncePerStatementAndLine() {
        String code = """
                class Header {
                    public void test(String first, String second) {
                        test(first.toLowerCase(), first.toLowerCase(), second.toLowerCase());
                        test(first.toLowerCase()); test(first.toLowerCase());
                        test(first.toUpperCase(), first.toLowerCase());
                    }
                }
                """;
        assertThat(RuleTests.lines(new CaseWithoutLocaleRule(), code)).containsExactly(3, 3, 4, 4, 5, 5);
    }
}
