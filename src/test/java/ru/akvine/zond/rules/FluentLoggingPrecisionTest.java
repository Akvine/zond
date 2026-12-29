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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.RuntimeDisclosurePrecisionTest.lines;

/** Одни и те же программы исполняются локально с Logback и передаются правилам без решателя типов. */
public class FluentLoggingPrecisionTest {
    private static final String HEADER = """
            import java.util.function.Supplier;
            import org.slf4j.Logger;
            import org.slf4j.spi.LoggingEventBuilder;
            import org.slf4j.event.Level;
            public class DisclosureProbe {
            """;
    private static final String START = "LoggingEventBuilder e = log.atError();";
    private static final String SECRET = "unit-marker-alpha";
    private static final String CONTACT = "unit-marker-beta";
    private static final String ERROR = "unit-error";
    private static final String ERROR_HEADER = HEADER + """
                private static void add(LoggingEventBuilder b, Throwable cause) {
                    b.setCause(cause);
                }
                private static void set(LoggingEventBuilder b, Throwable a, Throwable other, boolean yes) {
                    if (yes) {
                        b.setCause(a);
                    } else {
                        b.setCause(other);
                    }
                }
                private static LoggingEventBuilder message(Logger log, Throwable cause) {
                    return log.atError().setCause(cause);
                }
                public static void run(Logger log, IllegalStateException input) {
                    IllegalStateException other = new IllegalStateException("unit-other");
            """;
    private static final String DATA_HEADER = HEADER + """
                public record Details(String left, String right) {}
                private static LoggingEventBuilder message(Logger log, String value) {
                    return log.atError().addArgument(value);
                }
                private static void add(LoggingEventBuilder b, String value) {
                    b.addArgument(value);
                }
                private static void write(LoggingEventBuilder b, boolean choice, String a, String c) {
                    if (choice) {
                        b.addArgument(a);
                    } else {
                        b.addArgument(c);
                    }
                }
                public static void run(Logger log, String password, String email, String status) {
            """;

    @TempDir
    public Path folder;

    public static List<String> exceptionCases() {
        return List.of(
                "log.error(\"{}\", ex.getMessage(), EX);",
                "log.atError().setCause(EX).log(ex.getMessage());",
                "START e.setCause(EX); e.log(ex.getMessage());",
                "LoggingEventBuilder e=log.atWarn().setCause(EX); e.log(ex.getMessage());",
                "START e.setMessage(ex.getMessage()).setCause(EX); e.log();",
                "START e.setCause(OP); e.setCause(EX); e.log(ex.getMessage());",
                "START LoggingEventBuilder b=e; b.setCause(EX); e.log(ex.getMessage());",
                "START LoggingEventBuilder b=e.setCause(EX); b.log(ex.getMessage());",
                "START e.addArgument(ex.getMessage()); e.addArgument(EX); e.log(\"{}\");",
                "START e.addArgument(()->ex.getMessage()).addArgument(()->EX); e.log(\"{}\");",
                "START e.setCause(EX); e.log(()->ex.getMessage());",
                "log.atInfo().addArgument(()->EX).log(ex.getMessage());",
                "Supplier<Throwable> last=()->EX; log.atError().addArgument(last).log(ex.getMessage());",
                "START e.setMessage(()->ex.getMessage()).setCause(EX).log();",
                "START LoggingEventBuilder otherEvent=log.atInfo(); e.setCause(EX); otherEvent.setCause(OP); e.log(ex.getMessage());",
                "START e.setCause(EX); e.log(ex.getMessage()); e.setCause(OP);",
                "START e.setCause(new RuntimeException(EX)); e.log(ex.getMessage());",
                "START e.setCause(OP); e=log.atError().setCause(EX); e.log(ex.getMessage());",
                "START LoggingEventBuilder b=e; e=log.atInfo().setCause(OP); b.setCause(EX); b.log(ex.getMessage());",
                "START e.setCause(EX); Runnable f=()->e.setCause(OP); e.log(ex.getMessage());",
                "START e.setCause(EX); if(false){e.setCause(OP); }e.log(ex.getMessage());",
                "START e.setCause(OP); if(true){e.setCause(EX); }e.log(ex.getMessage());",
                "LoggingEventBuilder e=log.atLevel(Level.WARN); e.setCause(EX).log(ex.getMessage());",
                "Level level=Level.ERROR; log.atLevel(level).setCause(EX).log(ex.getMessage());",
                "START Throwable current=EX; e.setCause(current); current=OP; e.log(ex.getMessage());",
                "START e.setCause(OP); e.setCause(null); e.log(ex.getMessage(), EX);",
                "log.atInfo().setCause(null).log(ex.getMessage(), EX);",
                "START e.setMessage(ex.getMessage()); e.setCause(EX); e.addArgument(OP); e.log();",
                "START e.addKeyValue(\"detail\", ex.getMessage()); e.setCause(EX); e.log(\"failed\");",
                "START Supplier<String> detail=ex::getMessage; e.setCause(EX); e.log(detail);",
                "START e.setCause(EX); e.log(()->{return ex.getMessage(); });",
                "START e.setCause(EX); log.atWarn().setCause(OP); e.log(ex.getMessage());",
                "LoggingEventBuilder e; e=log.atError(); e.setCause(EX); e.log(ex.getMessage());",
                "START Object[] arg={ex.getMessage(), EX}; e.log(\"{}\", arg);",
                "START e=e.addArgument(ex.getMessage()).setCause(EX); e.log(\"{}\");",
                "START add(e, EX); e.log(ex.getMessage());",
                "START set(e, EX, OP, true); e.log(ex.getMessage());",
                "LoggingEventBuilder e=message(log, EX); e.log(ex.getMessage());",
                "START e.setCause(EX); e.log(ex::getMessage);",
                "START e.setCause(other); if(YES){e.setCause(ex); } e.log(ex.getMessage());");
    }

    public static List<String> dataCases() {
        return List.of(
                "log.info(\"{}\", DATA);",
                "log.atWarn().addArgument(DATA).log(\"{}\");",
                "START e.setMessage(DATA); e.log();",
                "START e.setMessage(OP); e.setMessage(DATA); e.log();",
                "START e.addArgument(DATA); e.addArgument(OP); e.log(\"{}\");",
                "START e.addKeyValue(\"detail\", DATA); e.log(status);",
                "START e.addKeyValue(\"detail\", ()->DATA); e.addArgument(OP); e.log(\"done\");",
                "START e.addKeyValue(DATA, status); e.log(status);",
                "log.atError().addKeyValue(DATA, status).log(status);",
                "START LoggingEventBuilder alias=e; alias.addArgument(DATA); e.log(\"{}\");",
                "START LoggingEventBuilder alias=e.addArgument(DATA); alias.log(\"{}\");",
                "LoggingEventBuilder e=log.atLevel(Level.INFO).addArgument(DATA); e.log(\"{}\");",
                "START e.setMessage(OP); e.log(DATA);",
                "START e.log(\"{}\", DATA, OP);",
                "START e.setMessage(()->DATA); e.log();",
                "START e.addArgument(()->DATA); e.log(\"{}\");",
                "START Supplier<String> detail=()->DATA; e.addArgument(detail); e.log(\"{}\");",
                "START e.addArgument(()->{return DATA; }); e.log(\"{}\");",
                "START Supplier<String> s=()->DATA; e.log(s);",
                "START e.setMessage(DATA::trim); e.log();",
                "START Supplier<Object> supplier=DATA::toString; e.addKeyValue(\"detail\", supplier); e.log(status);",
                "START Supplier<String> supplier=()->OP; e.addArgument((Object)supplier); e.addArgument(DATA); e.log(\"{} {}\");",
                "START Supplier<String> supplier=()->OP; e.addKeyValue(\"s\", (Object)supplier); e.log(DATA);",
                "START LoggingEventBuilder a=log.atError(); e.addArgument(DATA); a.addArgument(OP); e.log(\"{}\");",
                "START e.addArgument(OP); e=log.atWarn().addArgument(DATA); e.log(\"{}\");",
                "START e.setMessage(DATA); e.log(); e.setMessage(OP);",
                "START String current=DATA; e.addArgument(current); current=OP; e.log(\"{}\");",
                "START String current=OP; current=DATA; e.addArgument(current); current=OP; e.log(\"{}\");",
                "START e.setMessage(DATA); Runnable writer=()->e.setMessage(OP); e.log();",
                "START if(YES){e.addArgument(DETAIL); }else{e.addArgument(status); }e.log(\"{}\");",
                "START e.setMessage(OP); if(true){e.setMessage(DATA); }e.log();",
                "START e.setMessage(DATA); if(false){e.addArgument(OP); }e.log();",
                "START Object[] a={DATA, OP}; e.log(\"{}\", a);",
                "LoggingEventBuilder e; e=log.atError(); e.addArgument(DATA); e.log(\"{}\");",
                "START e.setMessage(\"%s\".formatted(DATA)); e.log();",
                "START add(e, DATA); e.log(\"{}\");",
                "START write(e, YES, DETAIL, status); e.log(\"{}\");",
                "LoggingEventBuilder e=message(log, DATA); e.log(\"{}\");",
                "START e.setMessage(new Details(DATA, OP)::left); e.log();",
                "START e.addKeyValue(\"info\", new Details(DATA, OP)::left); e.log(status);",
                "START Object[] args={DATA, OP}; e.addArgument(args[0]); e.log(\"{}\");",
                "START String value=DATA; Supplier<String> s=()->value; e.setMessage(s); e.log();",
                "START e=e.addArgument(DATA); e.addArgument(OP); e.log(\"{}\");",
                "START e.addArgument(DATA); e.addArgument(OP); e.log(\"\\\\{} {}\");",
                "START e.addKeyValue(\"detail\", DATA); e.log(status); e.setMessage(OP);",
                "log.atInfo().setMessage(()->DATA).log();",
                "START e.log((Supplier<String>)()->DATA);",
                "START e.addKeyValue(\"k\", DATA).setCause(new IllegalArgumentException()).log(status);",
                "START Supplier<String> supplier=()->OP; e.addKeyValue(\"k\", supplier); e.log(DATA);",
                "START Supplier<String> supplier=OP::trim; e.addKeyValue(\"k\", supplier); e.log(DATA);");
    }

    public static List<String> expand(List<String> examples, String placeholder, String target) {
        List<String> programs = new ArrayList<>();
        String alternative = placeholder.equals("EX") ? "other" : "status";
        for (String pattern : examples) {
            for (boolean selected : List.of(true, false)) {
                programs.add(pattern.replace("START", START).replace("YES", Boolean.toString(selected))
                        .replace("DETAIL", target).replace(placeholder, selected ? target : alternative)
                        .replace("OP", selected ? alternative : target));
            }
        }
        return programs;
    }

    @Test
    public void visibleTextAndStructuredFieldsMatchTheAppender() throws Exception {
        List<String> programs = expand(dataCases(), "DATA", "password");
        programs.addAll(expand(dataCases(), "DATA", "email"));
        String source = DATA_HEADER + String.join("", programs.stream().map(program -> "{ " + program + " }\n").toList())
                + "    }\n}\n";
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, source, (type, logger) ->
                type.getMethod("run", Logger.class, String.class, String.class, String.class)
                        .invoke(null, logger, SECRET, CONTACT, "active"), true);
        assertThat(events).hasSameSizeAs(programs);
        List<SourceFile> files = RuleTests.project(Map.of("DisclosureProbe.java", source));
        Set<Integer> passwords = lines(new SensitiveDataLoggingRule(), files);
        Set<Integer> contacts = lines(new PersonalDataLoggingRule(), files);
        List<String> errors = new ArrayList<>();
        for (int index = 0; index < events.size(); index++) {
            int line = (int) DATA_HEADER.lines().count() + index + 1;
            ILoggingEvent event = events.get(index);
            String output = event.getFormattedMessage() + " " + event.getKeyValuePairs();
            if (passwords.contains(line) != output.contains(SECRET) || contacts.contains(line) != output.contains(CONTACT)) {
                errors.add(programs.get(index));
            }
        }
        assertThat(errors).isEmpty();
    }

    public static String handler(String program, String exit) {
        return "try { throw input; } catch (IllegalStateException ex) { " + program + " " + exit + " }\n";
    }

    @Test
    public void exceptionRulesAgreeOnWhichFailureIsPublished() throws Exception {
        List<String> programs = expand(exceptionCases(), "EX", "ex");
        String source = ERROR_HEADER
                + String.join("", programs.stream().map(program -> handler(program, "")).toList()) + "    }\n}\n";
        IllegalStateException input = new IllegalStateException(ERROR);
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, source, (type, logger) ->
                type.getMethod("run", Logger.class, IllegalStateException.class).invoke(null, logger, input), true);
        assertThat(events).hasSameSizeAs(programs);
        List<String> errors = new ArrayList<>();
        for (int index = 0; index < events.size(); index++) {
            ILoggingEvent event = events.get(index);
            assertThat(event.getFormattedMessage() + " " + event.getKeyValuePairs()).contains(ERROR);
            boolean trace = ExceptionLogRuntimeTest.contains(event.getThrowableProxy(), input);
            String program = programs.get(index);
            String translated = ERROR_HEADER + handler(program, "throw new IllegalArgumentException();") + "    }\n}\n";
            String propagated = ERROR_HEADER + handler(program, "throw ex;") + "    }\n}\n";
            String handled = ERROR_HEADER + handler(program, "") + "    }\n}\n";
            boolean lost = !RuleTests.check(new LostExceptionCauseRule(), translated).isEmpty();
            boolean duplicated = !RuleTests.check(new LogAndRethrowRule(), propagated).isEmpty();
            boolean incomplete = !RuleTests.checkProject(new LostStackTraceInLogRule(),
                    Map.of("DisclosureProbe.java", handled)).isEmpty();
            if (trace == lost || trace != duplicated || trace == incomplete) {
                errors.add(program + " trace=" + trace + ", lost=" + lost
                        + ", duplicate=" + duplicated + ", incomplete=" + incomplete);
            }
        }
        assertThat(errors).isEmpty();
    }
}
