package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.exceptions.LogAndRethrowRule;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.exceptions.LostStackTraceInLogRule;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.RuntimeDisclosurePrecisionTest.lines;

/** Для каждого метода исполняются все четыре сочетания двух независимых аргументов. */
public class ConditionalLogPrecisionTest {
    private static final String COMMON = """
            import org.slf4j.Logger;
            import org.slf4j.spi.LoggingEventBuilder;
            public class DisclosureProbe {
            """;
    private static final String DATA = COMMON + """
                private static void append(LoggingEventBuilder e, String x) {
                    e.addArgument(x);
                }
                private static void choose(LoggingEventBuilder e, boolean flag, String x, String y) {
                    if (flag) { e.addArgument(x); } else { e.addArgument(y); }
                }
                private static void sink(Logger log, boolean flag, String x) {
                    LoggingEventBuilder e = log.atInfo();
                    if (flag) { e.addArgument(x); }
                    e.log("{}");
                }
            """;
    private static final String ERROR = COMMON + """
                private static void add(LoggingEventBuilder e, Throwable x) {
                    e.setCause(x);
                }
                private static void choose(LoggingEventBuilder e, boolean flag, Throwable x, Throwable y) {
                    if (flag) { e.setCause(x); } else { e.setCause(y); }
                }
            """;
    private static final String SECRET = "local-secret-marker";
    private static final String EMAIL = "local-contact-marker";
    private static final String END = "end-of-variant";

    @TempDir
    public Path folder;

    public record Branch(String first, String second) {
    }

    public static List<Branch> data() {
        return List.of(
                new Branch("if(a){e.addArgument(DATA); }e.log(\"{}\");",
                        "if(a){e.addArgument(DATA); }e.log(\"done\");"),
                new Branch("if(a){e.addKeyValue(\"k\", DATA); }e.log(status);",
                        "if(a){e.addKeyValue(\"k\", status); }e.log(status);"),
                new Branch("if(a){e.addArgument(DATA); }else{e.addArgument(status); }e.log(\"{}\");",
                        "if(a){e.addArgument(status); e.addArgument(DATA); }e.log(\"{}\");"),
                new Branch("if(a){e.setMessage(DATA); }else{e.setMessage(status); }e.log();",
                        "if(a){e.setMessage(DATA); }else{e.setMessage(status); }e.log(status);"),
                new Branch("e.setMessage(status); if(!a){e.setMessage(DATA); }e.log();",
                        "e.setMessage(DATA); if(a){e.setMessage(status); }else{e.setMessage(status); }e.log();"),
                new Branch("if(a){e.setMessage(DATA); }else{e.setMessage(status); }if(a){e.log(); }",
                        "if(a){e.setMessage(DATA); }else{e.setMessage(status); }if(!a){e.log(); }"),
                new Branch("if(a){e.addArgument(DATA); }if(a){e.log(\"{}\"); }",
                        "if(a){e.addArgument(DATA); }if(!a){e.log(\"{}\"); }"),
                new Branch("if(a){e.addArgument(status); }if(!a){e.addArgument(DATA); }e.log(\"{}\");",
                        "if(a){e.addArgument(status); }if(a){e.addArgument(DATA); }e.log(\"{}\");"),
                new Branch("if(!a){e.addArgument(status); }if(a){e.addArgument(DATA); }e.log(\"{}\");",
                        "if(!a){e.addArgument(status); }if(!a){e.addArgument(DATA); }e.log(\"{}\");"),
                new Branch("if(a){e.addArgument(status); }e.addArgument(DATA); e.log(\"{}\");",
                        "if(a){e.addArgument(status); }else{e.addArgument(status); }e.addArgument(DATA); e.log(\"{}\");"),
                new Branch("if(a){e.setMessage(\"{}\"); }else{e.setMessage(\"ok\"); }e.addArgument(DATA); e.log();",
                        "if(a){e.setMessage(\"{}\"); }else{e.setMessage(\"ok\"); e.addArgument(DATA); }e.log();"),
                new Branch("if(a){if(b){e.addArgument(DATA); }}e.log(\"{}\");",
                        "if(a){if(b){e.addArgument(DATA); }}if(!a){e.log(\"{}\"); }"),
                new Branch("boolean visible=a; if(visible){e.addArgument(DATA); }if(a){e.log(\"{}\"); }",
                        "boolean visible=a; if(visible){e.addArgument(DATA); }if(!a){e.log(\"{}\"); }"),
                new Branch("if(a){e.addKeyValue(\"k\", DATA); }if(!a){return; }e.log(status);",
                        "if(a){e.addKeyValue(\"k\", DATA); }if(a){return; }e.log(status);"),
                new Branch("if(!a){return; }if(a){e.addArgument(DATA); }e.log(\"{}\");",
                        "if(!a){return; }if(!a){e.addArgument(DATA); }e.log(\"{}\");"),
                new Branch("if(a==true){e.addArgument(DATA); }if(a){e.log(\"{}\"); }",
                        "if(a==true){e.addArgument(DATA); }if(!a){e.log(\"{}\"); }"),
                new Branch("if(a&&b){e.addArgument(DATA); }if(a){e.log(\"{}\"); }",
                        "if(a&&b){e.addArgument(DATA); }if(!b){e.log(\"{}\"); }"),
                new Branch("if(a&&b){e.addArgument(DATA); }else{e.addArgument(status); }e.log(\"{}\");",
                        "if(a&&b){e.addArgument(status); }else{e.addArgument(status); }e.addArgument(DATA); e.log(\"{}\");"),
                new Branch("choose(e, a, DATA, status); e.log(\"{}\");",
                        "choose(e, a, status, DATA); if(a){e.log(\"{}\"); }"),
                new Branch("if(a){append(e, DATA); }e.log(\"{}\");",
                        "if(a){append(e, DATA); }if(!a){e.log(\"{}\"); }"),
                new Branch("sink(log, a, DATA);",
                        "sink(log, false, DATA);"),
                new Branch("sink(log, true, DATA);",
                        "sink(log, false, DATA);"),
                new Branch("if(a){e.addArgument(()->DATA); }e.log(\"{}\");",
                        "if(a){e.addArgument(()->DATA); }if(!a){e.log(\"{}\"); }"),
                new Branch("if(a){e.setMessage(()->DATA); }if(a){e.log(); }",
                        "if(a){e.setMessage(()->DATA); }if(a){e.setMessage(status); e.log(); }"),
                new Branch("if(a){e.addArgument(DATA); e.log(\"{}\"); }",
                        "if(a){e.addArgument(DATA); e.log(\"closed\"); }"),
                new Branch("if(a){e.addArgument(DATA); }if(b){e.log(\"{}\"); }",
                        "if(a){e.addArgument(DATA); }if(!a&&b){e.log(\"{}\"); }"),
                new Branch("if(a){e.setMessage(DATA); }if(b){e.setMessage(status); }e.log();",
                        "if(a){e.setMessage(DATA); }if(a){e.setMessage(status); }e.log();"),
                new Branch("if(a){e.addKeyValue(\"k\", DATA); }if(b){return; }e.log(status);",
                        "if(a){e.addKeyValue(\"k\", DATA); return; }e.log(status);"),
                new Branch("if(a||b){e.addArgument(DATA); }e.log(\"{}\");",
                        "if(a||b){e.addArgument(DATA); }if(!a&&!b){e.log(\"{}\"); }"),
                new Branch("if(!(a||b)){e.addArgument(DATA); }e.log(\"{}\");",
                        "if(!(a||b)){e.addArgument(DATA); }if(a){e.log(\"{}\"); }"));
    }

    public static List<Branch> errors() {
        return List.of(
                new Branch("if(a){e.setCause(EX); }else{e.setCause(ex); }SEND",
                        "if(a){e.setCause(EX); }else{e.setCause(other); }SEND"),
                new Branch("e.setCause(ex); if(a){e.setCause(EX); }SEND",
                        "e.setCause(other); if(a){e.setCause(EX); }SEND"),
                new Branch("if(a){e.setCause(EX); }if(!a){e.setCause(ex); }SEND",
                        "if(a){e.setCause(EX); }if(!a){e.setCause(other); }SEND"),
                new Branch("e.setCause(ex); if(a){e.setCause(other); }if(a){e.setCause(EX); }SEND",
                        "e.setCause(other); if(a){e.setCause(ex); }if(a){e.setCause(EX); }SEND"),
                new Branch("if(a){e.addArgument(EX); }else{e.addArgument(ex); }SEND",
                        "if(a){e.addArgument(EX); }else{e.addArgument(other); }SEND"),
                new Branch("e.setCause(ex); if(a){if(b){e.setCause(EX); }}SEND",
                        "e.setCause(other); if(a){if(b){e.setCause(EX); }}SEND"),
                new Branch("if(a&&b){e.setCause(EX); }else{e.setCause(ex); }SEND",
                        "if(a&&b){e.setCause(EX); }else{e.setCause(other); }SEND"),
                new Branch("choose(e, a, EX, ex); SEND",
                        "choose(e, a, EX, other); SEND"),
                new Branch("if(a){add(e, EX); }else{e.setCause(ex); }SEND",
                        "if(a){add(e, EX); }else{e.setCause(other); }SEND"),
                new Branch("if(a){e.setCause(EX); }else{e.setCause(ex); }if(!a){e.addArgument(other); }SEND",
                        "if(a){e.setCause(EX); }else{e.setCause(other); }if(a){e.addArgument(ex); }SEND"),
                new Branch("if(!a){e.setCause(ex); }if(a){e.setCause(new RuntimeException(EX)); }SEND",
                        "if(!a){e.setCause(other); }if(a){e.setCause(new RuntimeException(EX)); }SEND"),
                new Branch("if(a){e.setCause(other); }if(!a){e.setCause(ex); }if(a){e.setCause(EX); }SEND",
                        "if(a){e.setCause(ex); }if(!a){e.setCause(other); }if(a){e.setCause(EX); }SEND"),
                new Branch("boolean skip=!a; if(skip){e.setCause(ex); }if(a){e.setCause(EX); }SEND",
                        "boolean skip=!a; if(skip){e.setCause(other); }if(a){e.setCause(EX); }SEND"),
                new Branch("e.setCause(ex); if(a||b){e.setCause(EX); }SEND",
                        "e.setCause(other); if(a||b){e.setCause(EX); }SEND"),
                new Branch("if(a){e.setCause(EX); e.setMessage(ex.getMessage()); }else{e.setCause(ex); e.setMessage(ex.getMessage()); }e.log();",
                        "if(a){e.setCause(EX); e.setMessage(ex.getMessage()); }else{e.setCause(other); e.setMessage(ex.getMessage()); }e.log();"),
                new Branch("e.setCause(ex); if(a){e.setCause(null); e.addArgument(EX); }SEND",
                        "e.setCause(other); if(a){e.setCause(null); e.addArgument(EX); }SEND"));
    }

    @Test
    public void visibleFieldsRespectThePathToTheTerminalCall() throws Exception {
        List<String> programs = new ArrayList<>();
        StringBuilder source = new StringBuilder(DATA);
        for (String name : List.of("password", "email")) {
            for (Branch pair : data()) {
                for (String candidate : List.of(pair.first(), pair.second())) {
                    String statement = candidate.replace("DATA", name);
                    source.append("public static void test").append(programs.size())
                            .append("(Logger log, String password, String email, String status, boolean a, boolean b) { ")
                            .append("LoggingEventBuilder e = log.atInfo(); ").append(statement).append(" }\n");
                    programs.add(statement);
                }
            }
        }
        String code = source.append("}\n").toString();
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, code, (type, logger) -> {
            for (int index = 0; index < programs.size(); index++) {
                Method method = type.getMethod("test" + index, Logger.class, String.class, String.class, String.class,
                        boolean.class, boolean.class);
                for (int mask = 0; mask < 4; mask++) {
                    method.invoke(null, logger, SECRET, EMAIL, "active", (mask & 1) != 0, (mask & 2) != 0);
                }
                logger.info(END);
            }
        }, true);
        List<SourceFile> files = RuleTests.project(Map.of("DisclosureProbe.java", code));
        Set<Integer> passwords = lines(new SensitiveDataLoggingRule(), files);
        Set<Integer> contacts = lines(new PersonalDataLoggingRule(), files);
        List<String> failures = new ArrayList<>();
        int index = 0;
        boolean password = false;
        boolean email = false;
        for (ILoggingEvent event : events) {
            if (END.equals(event.getMessage())) {
                int line = (int) DATA.lines().count() + index + 1;
                if (passwords.contains(line) != password || contacts.contains(line) != email) {
                    failures.add(programs.get(index));
                }
                index++;
                password = false;
                email = false;
            } else {
                String output = event.getFormattedMessage() + " " + event.getKeyValuePairs();
                password |= output.contains(SECRET);
                email |= output.contains(EMAIL);
            }
        }
        assertThat(index).isEqualTo(programs.size());
        assertThat(failures).isEmpty();
    }

    public static String handler(int index, String body, String exit) {
        return "public static void capture" + index + "(Logger log, IllegalStateException input, boolean a, boolean b) { "
                + "IllegalStateException other = new IllegalStateException(); try { throw input; } "
                + "catch (IllegalStateException ex) { LoggingEventBuilder e = log.atError(); "
                + body + " " + exit + " } }\n";
    }

    @Test
    public void losingAndDuplicatingFailuresUseDifferentQuantifiers() throws Exception {
        List<String> programs = new ArrayList<>();
        StringBuilder source = new StringBuilder(ERROR);
        for (Branch pair : errors()) {
            for (String pattern : List.of(pair.first(), pair.second())) {
                for (String cause : List.of("ex", "other")) {
                    String statement = pattern.replace("SEND", "e.log(ex.getMessage());").replace("EX", cause);
                    source.append(handler(programs.size(), statement, ""));
                    programs.add(statement);
                }
            }
        }
        IllegalStateException given = new IllegalStateException("given");
        String code = source.append("}\n").toString();
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, code, (type, logger) -> {
            for (int index = 0; index < programs.size(); index++) {
                Method method = type.getMethod("capture" + index, Logger.class, IllegalStateException.class,
                        boolean.class, boolean.class);
                for (int mask = 0; mask < 4; mask++) {
                    method.invoke(null, logger, given, (mask & 1) != 0, (mask & 2) != 0);
                }
            }
        }, true);
        assertThat(events).hasSize(programs.size() * 4);
        List<String> failures = new ArrayList<>();
        for (int index = 0; index < programs.size(); index++) {
            String statement = programs.get(index);
            long recorded = events.subList(index * 4, index * 4 + 4).stream()
                    .filter(event -> ExceptionLogRuntimeTest.contains(event.getThrowableProxy(), given)).count();
            String translated = ERROR + handler(index, statement, "throw new IllegalArgumentException();") + "}";
            String propagated = ERROR + handler(index, statement, "throw ex;") + "}";
            String handled = ERROR + handler(index, statement, "") + "}";
            boolean loss = !RuleTests.check(new LostExceptionCauseRule(), translated).isEmpty();
            boolean repeated = !RuleTests.check(new LogAndRethrowRule(), propagated).isEmpty();
            boolean incomplete = !RuleTests.checkProject(new LostStackTraceInLogRule(),
                    Map.of("DisclosureProbe.java", handled)).isEmpty();
            if (loss != (recorded < 4) || repeated != (recorded > 0) || incomplete != (recorded < 4)) {
                failures.add(statement + " recorded=" + recorded + " loss=" + loss
                        + " repeated=" + repeated + " incomplete=" + incomplete);
            }
        }
        assertThat(failures).isEmpty();
    }

    @Test
    public void aLaterRethrowMustBeReachableFromTheEventWithTheOriginalStack() {
        String body = "if (a) { e.setCause(ex); } e.log(ex.getMessage());";
        String safe = ERROR + handler(0, body, "if (!a) { throw ex; }") + "}";
        String duplicate = ERROR + handler(0, body, "if (a) { throw ex; }") + "}";
        assertThat(RuleTests.check(new LogAndRethrowRule(), safe)).isEmpty();
        assertThat(RuleTests.check(new LogAndRethrowRule(), duplicate)).hasSize(1);
        String guarded = ERROR + handler(0, body, "if (a) { throw new IllegalStateException(); }") + "}";
        assertThat(RuleTests.check(new LostExceptionCauseRule(), guarded)).isEmpty();
    }
}
