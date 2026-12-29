package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.security.LogInjectionRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class LogMemberInputsPrecisionTest {
    private static final String MODELS = """
            import org.slf4j.Logger;
            import java.net.URLEncoder;
            import java.nio.charset.StandardCharsets;
            public class DisclosureProbe {
                public @interface RequestParam {}
                public record Pair(String primary, String secondary) {
                    public String getQueryString() { return primary; }
                }
                public static final class Entry {
                    public String first;
                    public String second;
                    public void setFirst(String value) { first = value; }
                    public void setSecond(String value) { second = value; }
                    public String getParameter() { return first; }
                    public String getHeader() { return first; }
                }
                public static String read(Pair input) {
                    Pair alias = input;
                    return "entry=" + alias.getQueryString();
                }
                public static String chain(Pair input) { return read(input); }
                public static String read(Entry input) { return input.getHeader(); }
                public static void run(Logger log, @RequestParam String raw) {
                    String encoded = URLEncoder.encode(raw, StandardCharsets.UTF_8);
            """;

    public void verify(Path temp, StringBuilder source) throws Exception {
        String program = source.append("    }\n}\n").toString();
        List<ILoggingEvent> events = RuntimeLogProbe.execute(temp, program, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, String.class).invoke(null, logger, "a\nb\rc"), true);
        List<Integer> expected = new ArrayList<>();
        List<String> lines = program.lines().toList();
        int event = 0;
        for (int line = 0; line < lines.size(); line++) {
            if (lines.get(line).contains("log.") && MultilineLogPrecisionTest.multiline(events.get(event++))) {
                expected.add(line + 1);
            }
        }
        assertThat(events).hasSize(event);
        assertThat(expected).isNotEmpty().hasSizeLessThan(event);
        assertThat(RuleTests.lines(new LogInjectionRule(), program)).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    public void onlyDataFromTheReturnedComponentReachesTheMessage(@TempDir Path temp) throws Exception {
        StringBuilder program = new StringBuilder(MODELS);
        for (String left : List.of("raw", "encoded", "\"local\"")) {
            for (String right : List.of("encoded", "raw")) {
                program.append("        { Pair value = new Pair(").append(left).append(",").append(right).append(");\n");
                for (String read : List.of("value.primary()", "value.getQueryString()", "read(value)", "chain(value)")) {
                    program.append("            log.info(\"entry {}\", ").append(read).append(");\n");
                }
                program.append("        }\n");
            }
        }
        verify(temp, program);
    }

    @Test
    public void followsOverwritesAndAliasesUpToTheRead(@TempDir Path temp) throws Exception {
        StringBuilder program = new StringBuilder(MODELS);
        for (String before : List.of("raw", "encoded")) {
            for (String after : List.of("raw", "encoded")) {
                program.append("""
                        {
                            Entry entry = new Entry();
                            Entry alias = entry;
                            entry.setFirst(%s);
                            alias.setSecond(raw);
                            String snapshot = entry.getParameter();
                            alias.setFirst(%s);
                            log.info("{}", entry.first);
                            log.info("{}", read(entry));
                            log.info("{}", snapshot);
                            log.info("{}", alias.getParameter());
                        }
                        """.formatted(before, after));
            }
        }
        verify(temp, program);
    }

    @Test
    public void distinguishesServletMetadataFromADecodedValueAndAnUnrelatedGetter() {
        String program = """
                class RequestLog {
                    private String text;
                    public void setQueryString(String value) { text = value; }
                    public String getQueryString() { return text; }
                }
                class Audit {
                    Logger log;
                    public String format(RequestLog entry) { return entry.getQueryString(); }
                    public void accept(HttpServletRequest request) {
                        RequestLog entry = new RequestLog();
                        entry.setQueryString(request.getQueryString());
                        log.info("{}", format(entry));
                        String decoded = java.net.URLDecoder.decode(request.getQueryString(), java.nio.charset.StandardCharsets.UTF_8);
                        entry.setQueryString(decoded);
                        log.info("{}", format(entry));
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), program)).containsExactly(15);
    }
}
