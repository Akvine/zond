package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.AuthorizationHeaderLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.services.FindingFilters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.RuntimeDisclosurePrecisionTest.lines;

public class AuthorizationFlowPrecisionTest {
    private static final String MARKER = "local-data-marker";
    private static final String HEADER = """
            import java.util.*;
            import org.slf4j.Logger;
            import org.slf4j.spi.LoggingEventBuilder;
            public class DisclosureProbe {
                public @interface RequestHeader {
                    public String value();
                }
                public record Pair(String left, String right) {}
                private static final String AUTHORIZATION = "Authorization";
                private static String transfer(String a, String b) {
                    return a;
                }
                private static String mask(String raw) {
                    return "***";
                }
                private static void emit(Logger log, String item) {
                    log.info("{}", item);
                }
                private static void write(Logger log, String template, String item) {
                    log.info(template, item);
                }
                public static void run(Logger log, %s, String status) {
                    Map<String, String> headers = Map.of("Authorization", %s);
            """;

    @TempDir
    public Path folder;

    public record Pair(String exposed, String hidden) {
    }

    public static List<Pair> examples() {
        return List.of(
                new Pair("log.info(\"{}\",DATA);",
                        "log.info(\"{}\",status);"),
                new Pair("log.warn(DATA);",
                        "log.warn(\"Authorization failed\");"),
                new Pair("log.info(\"missing: \"+DATA);",
                        "log.info(\"missing: \"+DATA.isBlank());"),
                new Pair("log.info(\"{}\",DATA,status);",
                        "log.info(\"{}\",status,DATA);"),
                new Pair("log.info(\"{}\",DATA);",
                        "log.info(\"done\",DATA);"),
                new Pair("log.info(\"\\\\{} {}\", DATA,status);",
                        "log.info(\"\\\\{}\",DATA);"),
                new Pair("log.info(String.format(\"%1$s\",DATA,status));",
                        "log.info(String.format(\"%2$s\",DATA,status));"),
                new Pair("log.info(\"%s\".formatted(DATA));",
                        "log.info(\"%b\".formatted(DATA));"),
                new Pair("String alias=DATA; log.info(\"{}\",alias);",
                        "String alias=DATA; log.info(\"{}\",alias.length());"),
                new Pair("String alias=DATA; log.info(\"{}\",alias.trim());",
                        "String alias=DATA; log.info(\"{}\",DATA.length());"),
                new Pair("log.warn(\"{}\",DATA.toString());",
                        "log.warn(\"{}\",DATA.hashCode());"),
                new Pair("log.info(\"{}\",DATA);",
                        "log.info(\"{}\",DATA!=null);"),
                new Pair("log.info(\"{}\",DATA);",
                        "log.info(\"{}\",mask(DATA));"),
                new Pair("log.info(\"{}\",DATA.strip());",
                        "log.info(\"{}\",DATA.replaceAll(\".\",\"*\"));"),
                new Pair("log.warn(\"{}\",transfer(DATA,status));",
                        "log.warn(\"{}\",transfer(status,DATA));"),
                new Pair("emit(log,DATA);",
                        "emit(log,status);"),
                new Pair("write(log,\"{}\",DATA);",
                        "write(log,\"done\",DATA);"),
                new Pair("log.atInfo().addKeyValue(\"k\",DATA).log(status);",
                        "log.atInfo().addKeyValue(\"k\",DATA.isEmpty()).log(status);"),
                new Pair("START e.addArgument(DATA); e.log(\"{}\");",
                        "START e.addArgument(DATA); e.log(\"closed\");"),
                new Pair("START e.addArgument(()->DATA); e.log(\"{}\");",
                        "START e.addArgument(()->DATA.length()); e.log(\"{}\");"),
                new Pair("START e.setMessage(DATA::trim).log();",
                        "START e.addArgument(DATA::length).log(\"{}\");"),
                new Pair("Object[] values={DATA,status}; log.info(\"{}\",values);",
                        "Object[] values={status,DATA}; log.info(\"{}\",values);"),
                new Pair("String value=DATA; log.info(value);",
                        "String value=DATA; value=status; log.info(value);"),
                new Pair("String value=DATA; String copy=value; value=status; log.info(copy);",
                        "String value=DATA; String copy=value; value=status; log.info(value);"),
                new Pair("log.info(true?DATA:status);",
                        "log.info(false?DATA:status);"),
                new Pair("log.info(Optional.of(DATA).orElse(status));",
                        "log.info(Optional.of(status).orElse(DATA));"),
                new Pair("log.info(String.join(\",\",status,DATA));",
                        "log.info(String.join(DATA,status));"),
                new Pair("String key=\"Authorization\"; log.info(\"{}\",headers.get(key));",
                        "String key=\"Authorization\"; log.info(\"{}\",key);"),
                new Pair("log.info(\"{}\",headers.get(\"Authorization\"));",
                        "log.info(\"{}\",headers.containsKey(\"Authorization\"));"),
                new Pair("log.info(\"{}\",headers.get(AUTHORIZATION));",
                        "log.info(\"{}\",AUTHORIZATION);"),
                new Pair("log.info(\"{}\",DATA);",
                        "log.info(\"Authorization {}\",status);"),
                new Pair("log.info(\"{}\",DATA);",
                        "String authorizationStatus=status; log.info(\"{}\",authorizationStatus);"),
                new Pair("log.info(\"{}\",DATA);",
                        "String authorizationRequest=status; log.info(\"{}\",authorizationRequest);"),
                new Pair("log.warn(\"{}\",List.of(DATA,status).get(0));",
                        "log.warn(\"{}\",List.of(DATA,status).get(1));"),
                new Pair("log.warn(\"{}\",new Pair(DATA,status).left());",
                        "log.warn(\"{}\",new Pair(DATA,status).right());"),
                new Pair("log.info(\"{}\",String.valueOf(DATA));",
                        "log.info(\"{}\",Objects.hash(DATA));"));
    }

    @Test
    public void comparesObservedHeadersWithNamesAndAnnotations() throws Exception {
        for (String parameter : List.of("String authHeader", "String bearerToken", "String authorization",
                "@RequestHeader(\"Authorization\") String supplied")) {
            String name = parameter.substring(parameter.lastIndexOf(' ') + 1);
            String header = HEADER.formatted(parameter, name);
            List<String> programs = new ArrayList<>();
            for (Pair example : examples()) {
                for (String expression : List.of(example.exposed(), example.hidden())) {
                    programs.add(expression.replace("DATA", name)
                            .replace("START", "LoggingEventBuilder e = log.atInfo();"));
                }
            }
            String code = header + String.join("", programs.stream().map(program -> "{ " + program + " }\n").toList())
                    + "    }\n}\n";
            List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, code, (type, logger) ->
                    type.getMethod("run", Logger.class, String.class, String.class)
                            .invoke(null, logger, MARKER, "active"), true);
            List<SourceFile> files = RuleTests.project(Map.of("DisclosureProbe.java", code));
            Set<Integer> reports = lines(new AuthorizationHeaderLoggingRule(), files);
            assertThat(events).hasSameSizeAs(programs);
            List<String> errors = new ArrayList<>();
            for (int index = 0; index < events.size(); index++) {
                int line = (int) header.lines().count() + index + 1;
                ILoggingEvent event = events.get(index);
                boolean exposed = (event.getFormattedMessage() + " " + event.getKeyValuePairs()).contains(MARKER);
                if (exposed != reports.contains(line)) {
                    errors.add(programs.get(index));
                }
            }
            assertThat(errors).as(parameter).isEmpty();
        }
    }

    @Test
    public void onlyIdenticalFindingsAreMergedAndNeitherMessageCopiesSourceText() throws Exception {
        String code = """
                import org.slf4j.Logger;
                public class Client {
                    public void report(Logger log, String authHeader, String password) {
                        log.warn("{}", authHeader + "local-data-marker"); log.info("{}", password);
                        log.info("{} {}", authHeader, password);
                    }
                }
                """;
        Path java = Files.writeString(folder.resolve("Client.java"), code);
        SourceFile source = RuleTests.parse(java, code);
        AuthorizationHeaderLoggingRule header = new AuthorizationHeaderLoggingRule();
        SensitiveDataLoggingRule secret = new SensitiveDataLoggingRule();
        List<Violation> general = secret.check(source);
        List<Violation> specialized = header.check(source);
        assertThat(general).hasSize(3);
        assertThat(specialized).hasSize(2);
        ScanContext context = new ScanContext(folder, List.of(source), List.of(), List.of());
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(header, secret));
        assertThat(filters.select(general, context).violations()).hasSize(3);
        List<Violation> both = new ArrayList<>(general);
        both.addAll(specialized);
        assertThat(both).allSatisfy(issue -> assertThat(issue.message()).doesNotContain(MARKER, "authHeader"));
        List<Violation> merged = filters.select(both, context).violations();
        assertThat(merged).hasSize(4);
        assertThat(merged).filteredOn(issue -> issue.ruleCode().equals(header.code())).hasSize(2);
        assertThat(merged).filteredOn(issue -> issue.ruleCode().equals(secret.code()))
                .extracting(Violation::line).containsExactly(4, 5);
        Files.writeString(java, code.replace("log.info(\"{}\", password);",
                "log.info(\"{}\", password); // zond:ignore jr:95"));
        List<Violation> suppressed = filters.select(both, context).violations();
        assertThat(suppressed).filteredOn(issue -> issue.ruleCode().equals(header.code()))
                .extracting(Violation::line).containsExactly(5);
        assertThat(suppressed).filteredOn(issue -> issue.ruleCode().equals(secret.code()))
                .extracting(Violation::line).containsExactly(4, 4, 5);
    }
}
