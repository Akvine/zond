package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.security.LogInjectionRule;
import ru.akvine.zond.rules.support.LineBreakPattern;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class LoggedTextPrecisionTest {
    @TempDir
    public Path folder;

    @Test
    public void slf4jAndLogbackDecideWhichArgumentsAndTransformationsActuallyKeepLineBreaks() throws Exception {
        List<String> operations = new ArrayList<>();
        for (String value : List.of(
                "raw", "raw.replace('\\r',' ')", "raw.replace('\\r',' ').replace('\\n',' ')",
                "raw.replace(\"\\n\",\"\").replace(\"\\r\",\"\")", "raw.replace(\"x\",\"y\")",
                "raw.strip()", "raw.stripLeading().stripTrailing()", "raw.replaceFirst(\"\\\\R\",\"\")",
                "raw.replaceAll(\"[\\\\r\\\\n]+\",\"-\")", "raw.replaceAll(\"\\\\r\\\\n\",\"\")",
                "raw.replaceAll(\"\\\\R\",\"\")", "raw.replaceAll(\"\\\\s+\",\" \")",
                "raw.replaceAll(\"\\\\r?\\\\n\",\"\")", "raw.replaceAll(\"\\\\n|\\\\r\",\"\")",
                "raw.replaceAll(\"[^\\\\w\\\\s]\",\"\")", "raw.replaceAll(\"[^A-Za-z0-9._-]\",\"\")",
                "raw.replaceAll(\"[\\\\r\\\\n]\",\"\\n\")", "raw.replaceAll(\"\\\\p{Cntrl}\",\"\")",
                "\"replacement\" + raw", "squash(raw) + raw", "squash(raw)", "sanitize(raw)", "encode(raw)",
                "String.format(\"%2$s\",raw,\"ok\")", "String.format(\"%1$s\",raw,\"ok\")",
                "\"%h\".formatted(raw)", "\"%s\".formatted(raw)", "String.valueOf(raw.length())")) {
            operations.add("log.info(\"text {}\", " + value + ");");
            operations.add("{ String result=" + value + "; log.info(\"text {}\", result); }");
        }
        operations.addAll(List.of(
                "log.info(\"ready\", new Object[]{raw});",
                "log.info(\"{}\", new Object[]{\"ok\", raw});",
                "log.info(\"{} {}\", new Object[]{\"ok\", raw});",
                "log.info(org.slf4j.MarkerFactory.getMarker(\"line\"), \"{}\", \"fixed\", raw);",
                "log.atInfo().addArgument(raw).log(\"ready\");",
                "log.atInfo().setMessage(\"{}\").addArgument(raw).log();",
                "log.atInfo().addKeyValue(\"text\", raw).log(\"ok\");",
                "log.atInfo().addKeyValue(\"text\", squash(raw)).log(\"ok\");",
                "log.atInfo().log(\"ready\", raw);", "log.atInfo().log(\"{}\", raw.strip());"));
        String header = """
                public class DisclosureProbe {
                    public @interface RequestParam {}
                    public String squash(String input) { return input.replaceAll("\\\\R", "_"); }
                    public String sanitize(String input) { return input.trim(); }
                    public String encode(String input) { return input.toUpperCase(); }
                    public void run(org.slf4j.Logger log, @RequestParam String raw) {
                """;
        String source = header + String.join("\n", operations) + "\n}\n}\n";
        List<String> inputs = List.of("a\nb", "a\rb", "a\r\nb\rc\nd\n", "a\nb\nc", "plain");
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, source, (type, logger) -> {
            Object target = type.getConstructor().newInstance();
            for (String input : inputs) {
                type.getDeclaredMethod("run", org.slf4j.Logger.class, String.class).invoke(target, logger, input);
            }
        });
        assertThat(events).hasSize(inputs.size() * operations.size());
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < operations.size(); i++) {
            for (int j = i; j < events.size(); j += operations.size()) {
                if (multiline(events.get(j))) {
                    expected.add((int) header.lines().count() + i + 1);
                    break;
                }
            }
        }
        assertThat(expected).isNotEmpty().hasSizeLessThan(operations.size());
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactlyInAnyOrderElementsOf(expected);
    }

    public boolean multiline(ILoggingEvent event) {
        return LineBreakPattern.present(event.getFormattedMessage()) != 0
                || event.getKeyValuePairs() != null && event.getKeyValuePairs().stream()
                .anyMatch(field -> LineBreakPattern.present(String.valueOf(field.value)) != 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\r?", " +", "\\r\\n", "[a-z]", "^(?:\\R)+", "[^\\s]", "[\\r&&\\n]",
            "\\r?\\n", "[\\r\\n]{2}", "[^\\x00-\\x1F]"})
    public void unprovedPatternsNeverProvideACompleteGuarantee(String pattern) {
        assertThat(LineBreakPattern.removedBy(pattern)).isNotEqualTo(LineBreakPattern.BOTH);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "!raw.contains(\"\\n\") && !raw.contains(\"\\r\")",
            "raw.indexOf('\\r')==-1 && raw.indexOf('\\n')==-1",
            "0 > raw.indexOf(\"\\n\") && raw.lastIndexOf('\\r') < 0",
            "raw.matches(\"[^\\\\n\\\\r]*\")", "raw.matches(\"[a-zA-Z0-9._ -]+\")",
            "raw.matches(\"\\\\S+\")", "raw.matches(\".*\")", "raw.matches(\"[a-zA-Z]{1,60}\")",
            "java.util.regex.Pattern.compile(\"[^\\\\r\\\\n]+\").matcher(raw).matches()",
            "!java.util.regex.Pattern.compile(\"[\\\\r\\\\n]\").matcher(raw).find()",
            "\"constant\".equals(raw)", "raw.equals(\"constant\")", "raw.isEmpty()"
    })
    public void checkMustDominateTheLogAndReferToTheSameValue(String condition) {
        String body = """
                class Event {
                    public void report(org.slf4j.Logger log, @RequestParam String raw, @RequestParam String other) {
                        boolean valid = %s;
                        if (!valid) {
                            log.info("invalid {}", raw);
                            return;
                        }
                        log.atInfo().log("valid {}", raw);
                        raw = other;
                        log.info("updated {}", raw);
                    }
                }
                """.formatted(condition);
        assertThat(RuleTests.lines(new LogInjectionRule(), body)).containsExactly(5, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "!raw.contains(\"\\r\")", "!raw.contains(\"\\r\\n\")", "raw.indexOf('\\n')<0",
            "!raw.contains(\"\\r\") || !raw.contains(\"\\n\")", "raw.matches(\"[\\\\w\\\\s]+\")",
            "raw.matches(\"(?s).*\")", "raw.matches(\"[^\\\\r]+\")", "raw.length()<=15", "!raw.isEmpty()",
            "java.util.regex.Pattern.compile(\"[^\\\\n\\\\r]+\").matcher(raw).find()",
            "!java.util.regex.Pattern.compile(\"[\\\\r\\\\n]\").matcher(raw).matches()",
            "java.util.regex.Pattern.compile(\".*\", java.util.regex.Pattern.DOTALL).matcher(raw).matches()"
    })
    public void aPartialCheckDoesNotProveAbsenceOfBothSeparators(String condition) {
        String body = """
                class Event {
                    public void report(org.slf4j.Logger log, @RequestParam String raw) {
                        if (%s) { log.info("value {}", raw); }
                    }
                }
                """.formatted(condition);
        assertThat(RuleTests.lines(new LogInjectionRule(), body)).containsExactly(3);
    }

    @Test
    public void directRequestDataWinsEvenWhenAnIndirectSourceIsSeenFirst() {
        String body = """
                class Event {
                    private org.slf4j.Logger log;
                    private RestTemplate client;
                    public void earlier() { relay(client.getForObject("status", String.class)); }
                    public void later(@RequestParam String raw, HttpServletRequest request) {
                        relay(raw);
                        log.info("{}", request.getHeader("X-Code") + raw);
                        log.info("{}", client.getForObject("status", String.class) + raw);
                        log.info("{}", request.getQueryString());
                        log.info("{}", java.net.URLDecoder.decode(request.getQueryString(), java.nio.charset.StandardCharsets.UTF_8));
                        log.info("{}", java.net.URLEncoder.encode(raw, java.nio.charset.StandardCharsets.UTF_8));
                    }
                    public void relay(String data) { log.info("{}", data); }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), body)).containsExactly(7, 8, 10, 13);
        assertThat(RuleTests.lines(new LogInjectionRule(), body.replace("relay(raw);", "relay(\"done\");")))
                .containsExactly(7, 8, 10);
    }

    @Test
    public void firstLineAndTheTailOfALimitedSplitHaveDifferentSemantics() {
        String source = """
                class Event {
                    public void trace(org.slf4j.Logger log, @RequestParam String raw, @RequestParam String fallback) {
                        log.info("{}", raw.lines().findFirst().orElse(""));
                        log.info("{}", raw.lines().findAny().orElse(fallback));
                        log.info("{}", raw.lines().reduce("", String::concat));
                        log.info("{}", raw.lines().reduce(fallback, String::concat));
                        log.info("{}", raw.split("\\\\R")[0]);
                        log.info("{}", raw.split("[\\\\r\\\\n]", 2)[0]);
                        log.info("{}", raw.split("[\\\\r\\\\n]", 2)[1]);
                        log.info("{}", raw.split("\\\\n")[0]);
                        log.info("{}", raw.charAt(1));
                        log.info("{}", raw.length());
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(4, 6, 9, 10, 11);
    }

    @Test
    public void successiveReplacementsMayApplyToTheSameOrDifferentValues() {
        String source = """
                class Event {
                    public void trace(org.slf4j.Logger log, @RequestParam String raw, @RequestParam String other) {
                        String value = raw.replace('\\r', ' ');
                        value = value.replace('\\n', ' ');
                        log.info("{}", value);
                        value = other.replace('\\n', ' ');
                        log.info("{}", value);
                        String changed = raw.replaceAll("\\\\R", "$0");
                        log.info("{}", changed);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogInjectionRule(), source)).containsExactly(7, 9);
    }
}
