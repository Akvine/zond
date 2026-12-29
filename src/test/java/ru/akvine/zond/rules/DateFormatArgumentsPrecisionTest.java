package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.datetime.InvalidTemporalLiteralRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class DateFormatArgumentsPrecisionTest {
    private static final InvalidTemporalLiteralRule RULE = new InvalidTemporalLiteralRule();

    public record Format(String type, String parser, String valid, String invalid) {
        public String code(String name, String input, boolean field) {
            String declaration = "DateTimeFormatter parser = " + parser + ";";
            return """
                    package probes;
                    import java.time.*;
                    import java.time.format.*;
                    import java.util.Locale;
                    public class %s {
                        %s
                        public static Object run() {
                            %s
                            String raw = "%s";
                            DateTimeFormatter alias = parser;
                            return %s.parse(raw, alias);
                        }
                    }
                    """.formatted(name, field ? "private static final " + declaration : "", field ? "" : declaration,
                    input, type);
        }
    }

    public static List<Format> formats() {
        return List.of(
                new Format("LocalDate", "DateTimeFormatter.ISO_LOCAL_DATE", "2024-02-29", "2023-02-29"),
                new Format("LocalTime", "DateTimeFormatter.ISO_LOCAL_TIME", "23:59", "24:21"),
                new Format("LocalDate", "DateTimeFormatter.BASIC_ISO_DATE", "20211231", "20211232"),
                new Format("LocalTime", "DateTimeFormatter.ofPattern(\"HH:mm:ss.SSS\")", "20:04:23.333", "20:04:23.3"),
                new Format("OffsetDateTime", "DateTimeFormatter.ISO_OFFSET_DATE_TIME", "2020-08-31T12:15Z", "2020-08-31T12:15"),
                new Format("OffsetTime", "DateTimeFormatter.ofPattern(\"HH:mmX\")", "01:17Z", "01:17"),
                new Format("Year", "DateTimeFormatter.ofPattern(\"uuuu\")", "2021", "21"),
                new Format("YearMonth", "DateTimeFormatter.ofPattern(\"uuuu/MM\")", "2018/10", "2018/13"),
                new Format("MonthDay", "DateTimeFormatter.ofPattern(\"dd-MM\")", "29-02", "31-02"),
                new Format("LocalDateTime", "DateTimeFormatter.ofPattern(\"uuuu-MM-dd'T'HH:mm:ss\")",
                        "2020-05-01T10:42:00", "2020-05-01 10:42:00"),
                new Format("ZonedDateTime", "DateTimeFormatter.RFC_1123_DATE_TIME",
                        "Tue, 3 Jun 2008 11:05:30 GMT", "Thu, 3 Jun 2008 11:05:30 GMT"),
                new Format("LocalDate", "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\")", "2023-02-29", "2023-22-01"),
                new Format("LocalDate", "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\").withResolverStyle(ResolverStyle.LENIENT)",
                        "2021-13-41", "2021-aa-01"),
                new Format("LocalDate", "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\").withResolverStyle(ResolverStyle.SMART)"
                        + ".withResolverStyle(ResolverStyle.STRICT)", "2000-02-29", "1900-02-29"),
                new Format("LocalDate", "DateTimeFormatter.ofPattern(\"dd MMMM uuuu\",Locale.US)",
                        "04 March 2025", "04 Marz 2025"),
                new Format("LocalDate", "DateTimeFormatter.ofPattern(\"dd MMMM uuuu\").withLocale(Locale.ENGLISH)",
                        "03 April 2025", "03 Mars 2025"),
                new Format("LocalDate", "new DateTimeFormatterBuilder().parseCaseInsensitive()"
                        + ".appendPattern(\"dd MMM uuuu\").toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT)",
                        "04 jAn 2025", "31 fEb 2025"));
    }

    @Test
    public void verifiesBothOutcomesUsingOnlyJdkExamples(@TempDir Path temp) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        Map<String, Boolean> expected = new LinkedHashMap<>();
        for (Format sample : formats()) {
            for (boolean invalid : List.of(false, true)) {
                for (boolean field : List.of(true, false)) {
                    String name = "DateCase" + sources.size();
                    sources.put("probes/" + name + ".java", sample.code(name, invalid ? sample.invalid() : sample.valid(), field));
                    expected.put(name, invalid);
                }
            }
        }
        ScanContext context = new ScanContext(temp, RuleTests.project(sources), List.of(), List.of());
        Map<String, List<Violation>> results = RULE.checkContext(context).stream()
                .collect(Collectors.groupingBy(finding -> finding.file().getFileName().toString()));
        try (URLClassLoader loader = RuntimeSamples.compile(temp, sources)) {
            for (Map.Entry<String, Boolean> entry : expected.entrySet()) {
                String name = entry.getKey();
                boolean failed = false;
                try {
                    loader.loadClass("probes." + name).getMethod("run").invoke(null);
                } catch (InvocationTargetException exception) {
                    assertThat(exception.getCause()).isInstanceOf(DateTimeParseException.class);
                    failed = true;
                }
                assertThat(failed).as(name).isEqualTo(entry.getValue());
                List<Violation> findings = results.getOrDefault(name + ".java", List.of());
                assertThat(findings).as(name).hasSize(failed ? 1 : 0);
                assertThat(findings).allSatisfy(issue -> assertThat(issue.line()).isEqualTo(11));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "runtime", "domain.DateTimeFormatter.ofPattern(\"dd/MM/uuuu\")",
            "DateTimeFormatter.ofPattern(\"dd MMMM uuuu\")",
            "DateTimeFormatter.ofPattern(\"dd MMMM uuuu\", locale)",
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\").withResolverStyle(style)",
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd\").withChronology(chronology)",
            "DateTimeFormatter.ofPattern(\"uuuu-MM-dd'\")",
            "new DateTimeFormatterBuilder().appendValue(field).toFormatter()"
    })
    public void refusesToGuessCustomOrUnknownFormats(String expression) {
        String code = """
                import java.time.*;
                import java.time.format.*;
                class Invoice {
                    public Object read(DateTimeFormatter runtime, java.util.Locale locale) {
                        LocalDate.parse("bad", %s);
                        try { return LocalDate.parse("bad", DateTimeFormatter.ISO_LOCAL_DATE); }
                        catch (DateTimeParseException handled) { return null; }
                    }
                }
                """.formatted(expression);
        assertThat(RULE.checkContext(sample(code))).isEmpty();
    }
}
