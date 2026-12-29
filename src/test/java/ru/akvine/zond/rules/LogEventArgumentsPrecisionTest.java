package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import ru.akvine.zond.rules.logical.LogPlaceholderMismatchRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Проверяет фактическое число позиций после обработки причины и массивов библиотекой Logback. */
public class LogEventArgumentsPrecisionTest {
    private static final String HEADER = """
            import java.util.Optional;
            import java.util.function.Supplier;
            import org.slf4j.Logger;
            import org.slf4j.spi.LoggingEventBuilder;
            public class DisclosureProbe {
                public static final class Failure extends Exception {}
                private static void add(LoggingEventBuilder b, String value) {
                    b.addArgument(value);
                }
                private static void message(LoggingEventBuilder b, String value) {
                    b.setMessage(value);
                }
                private static LoggingEventBuilder message(Logger log, String value) {
                    return log.atError().addArgument(value);
                }
                public static void run(Logger log, String status, Throwable problem, Throwable other) {
            """;

    public record Case(int count, String expression) {
        public String program(int slots) {
            return expression.replace("START", "LoggingEventBuilder e = log.atInfo();")
                    .replace("TEMPLATE", "\"event" + " {}".repeat(slots) + "\"")
                    .replace("OP", slots == 0 ? "\"{}\"" : "\"none\"");
        }
    }

    @TempDir
    public Path folder;

    public static List<Case> examples() {
        return List.of(
                new Case(1, "log.info(TEMPLATE, status);"),
                new Case(1, "log.atInfo().addArgument(status).log(TEMPLATE);"),
                new Case(2, "START e.addArgument(status); e.addArgument(status); e.log(TEMPLATE);"),
                new Case(1, "LoggingEventBuilder e=log.atWarn().addArgument(status); e.log(TEMPLATE);"),
                new Case(2, "START e.addArgument(status); e.log(TEMPLATE, status);"),
                new Case(1, "START e.setMessage(TEMPLATE); e.addArgument(status); e.log();"),
                new Case(1, "START e.setMessage(OP); e.setMessage(TEMPLATE); e.log(TEMPLATE, status);"),
                new Case(2, "START e.setMessage(OP); e.setMessage(TEMPLATE); e.addArgument(status).addArgument(status); e.log();"),
                new Case(1, "START e.setCause(problem); e.addArgument(status); e.log(TEMPLATE);"),
                new Case(1, "START e.addArgument(status).addArgument(problem); e.log(TEMPLATE);"),
                new Case(1, "START e.setCause(problem); e.addArgument(other); e.log(TEMPLATE);"),
                new Case(0, "START e.setCause(other); e.setCause(null); e.addArgument(problem); e.log(TEMPLATE);"),
                new Case(1, "START e.addKeyValue(\"desc\", status); e.log(TEMPLATE, status);"),
                new Case(0, "START e.addKeyValue(\"x\", status); e.log(TEMPLATE);"),
                new Case(1, "START LoggingEventBuilder otherEvent=e; otherEvent.addArgument(status); e.log(TEMPLATE);"),
                new Case(1, "START e.addArgument(status); log.atInfo().addArgument(status); e.log(TEMPLATE);"),
                new Case(1, "START e.addArgument(status); e.log(TEMPLATE); e.addArgument(status);"),
                new Case(1, "START Runnable job=()->e.addArgument(status); e.log(TEMPLATE, status);"),
                new Case(1, "START if(false){e.addArgument(status); }e.log(TEMPLATE, status);"),
                new Case(1, "START if(true){e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(2, "START Object[] a={status, status, problem}; e.log(TEMPLATE, a);"),
                new Case(1, "START Object[] a={status, status, problem}; e.addArgument(a); e.log(TEMPLATE);"),
                new Case(1, "START Object[] a={status, status, problem}; e.log(TEMPLATE, (Object)a);"),
                new Case(1, "START e.addArgument(status); e.addArgument((Object)problem); e.log(TEMPLATE);"),
                new Case(1, "START Object failure=problem; e.addArgument(status); e.addArgument(failure); e.log(TEMPLATE);"),
                new Case(1, "Object value=problem; log.info(TEMPLATE, status, value);"),
                new Case(1, "org.slf4j.Marker m=org.slf4j.MarkerFactory.getDetachedMarker(\"local\"); log.info(m, TEMPLATE, status);"),
                new Case(1, "START e.addArgument(()->status); e.setMessage(()->TEMPLATE); e.log();"),
                new Case(0, "START e.addArgument(()->problem); e.log(TEMPLATE);"),
                new Case(1, "START Supplier<String> t=()->TEMPLATE; e.setMessage(t); e.addArgument(status); e.log();"),
                new Case(1, "START e.addArgument(()->status); e.log(()->TEMPLATE);"),
                new Case(1, "START add(e, status); e.log(TEMPLATE);"),
                new Case(1, "START message(e, TEMPLATE); e.addArgument(status); e.log();"),
                new Case(1, "LoggingEventBuilder e=message(log, status); e.log(TEMPLATE);"),
                new Case(1, "START String text=TEMPLATE; e.setMessage(text); text=OP; e.addArgument(status); e.log();"),
                new Case(1, "START e.addArgument(status); e.addArgument(new Failure()); e.log(TEMPLATE);"),
                new Case(1, "log.info(TEMPLATE, status, new Failure());"),
                new Case(1, "log.warn(TEMPLATE, status, new RuntimeException(problem).getCause());"),
                new Case(2, "START e.addArgument(status); e.addArgument(problem.getMessage()); e.log(TEMPLATE);"),
                new Case(2, "String failure=status; log.info(TEMPLATE, status, failure);"),
                new Case(1, "START if(true){e.addArgument(status); }else{e.addArgument(other); }e.log(TEMPLATE);"),
                new Case(2, "START e.addArgument(problem); e.addArgument(status); e.log(TEMPLATE);"),
                new Case(1, "START e.addArgument(status); e=log.atWarn(); e.log(TEMPLATE, status);"));
    }

    public static List<Case> nullable() {
        return List.of(
                new Case(0, "Throwable failure=null; log.warn(TEMPLATE, failure);"),
                new Case(2, "Throwable failure=null; log.warn(TEMPLATE, status, failure);"),
                new Case(1, "Throwable failure=null; START e.log(TEMPLATE, failure);"),
                new Case(1, "Throwable failure=null; START e.addArgument(failure); e.log(TEMPLATE);"),
                new Case(2, "log.warn(TEMPLATE, status, (Throwable)null);"),
                new Case(0, "log.warn(TEMPLATE, (Throwable)null);"),
                new Case(1, "log.warn(TEMPLATE, (Object)(Throwable)null);"),
                new Case(2, "log.warn(TEMPLATE, status, new RuntimeException().getCause());"),
                new Case(2, "log.warn(TEMPLATE, status, new IllegalStateException(\"issue\").getCause());"),
                new Case(1, "log.warn(TEMPLATE, status, new IllegalStateException(\"issue\", problem).getCause());"),
                new Case(2, "Throwable child=new RuntimeException(\"abc\"); Throwable fault=child.getCause(); log.warn(TEMPLATE, status, fault);"),
                new Case(2, "Throwable c=new IllegalStateException(\"abc\"); log.warn(TEMPLATE, status, c.getCause());"),
                new Case(1, "Throwable c=new RuntimeException(); c.initCause(problem); log.warn(TEMPLATE, status, c.getCause());"),
                new Case(2, "Throwable failure=problem; failure=null; log.warn(TEMPLATE, status, failure);"),
                new Case(1, "Throwable failure=null; failure=problem; log.warn(TEMPLATE, status, failure);"),
                new Case(2, "Throwable failure=false?problem:null; log.warn(TEMPLATE, status, failure);"),
                new Case(1, "Throwable failure=true?problem:null; log.warn(TEMPLATE, status, failure);"),
                new Case(1, "try{throw new RuntimeException(\"x\"); }catch(RuntimeException ex){START e.log(TEMPLATE, ex.getCause()); }"),
                new Case(2, "try{throw new RuntimeException(\"x\"); }catch(RuntimeException ex){log.warn(TEMPLATE, status, ex.getCause()); }"),
                new Case(1, "try{throw new RuntimeException(problem); }catch(RuntimeException ex){log.warn(TEMPLATE, status, ex.getCause()); }"),
                new Case(0, "try{throw new RuntimeException(\"x\"); }catch(RuntimeException ex){log.warn(TEMPLATE, ex.getCause()); }"),
                new Case(2, "Throwable failure=null; Object[] values={status, failure}; log.warn(TEMPLATE, values);"),
                new Case(1, "Throwable failure=null; START e.setCause(failure); e.log(TEMPLATE, status, problem);"),
                new Case(1, "Throwable failure=problem; START e.setCause(failure); failure=null; e.log(TEMPLATE, status);"),
                new Case(2, "Throwable failure=null; START e.addArgument(status); e.addArgument(failure); failure=problem; e.log(TEMPLATE);"),
                new Case(1, "Throwable failure=problem; START e.addArgument(status); e.addArgument(failure); failure=null; e.log(TEMPLATE);"),
                new Case(2, "log.warn(TEMPLATE, status, Optional.<Throwable>empty().orElse(null));"),
                new Case(1, "log.warn(TEMPLATE, status, Optional.of(problem).orElse(null));"),
                new Case(1, "Throwable c=new IllegalStateException(); c.initCause(problem); START e.addArgument(status); e.log(TEMPLATE, c.getCause());"),
                new Case(2, "RuntimeException t=new RuntimeException((Throwable)null); log.warn(TEMPLATE, status, t.getCause());"));
    }

    @Test
    public void actualPositionsAgreeForTooFewAndTooManyArguments() throws Exception {
        List<String> programs = new ArrayList<>();
        List<Case> cases = new ArrayList<>(examples());
        cases.addAll(nullable());
        for (Case example : cases) {
            programs.add(example.program(example.count()));
            programs.add(example.program(example.count() + 1));
            programs.add(example.program(example.count() > 0 ? example.count() - 1 : 2));
        }
        check(programs);
    }

    public void check(List<String> programs) throws Exception {
        String source = HEADER + String.join("", programs.stream().map(program -> "{ " + program + " }\n").toList())
                + "    }\n}\n";
        List<ILoggingEvent> events = RuntimeLogProbe.execute(folder, source, (type, logger) ->
                type.getMethod("run", Logger.class, String.class, Throwable.class, Throwable.class)
                        .invoke(null, logger, "active", new IllegalArgumentException("bad"), new IllegalStateException("other")), true);
        assertThat(events).hasSameSizeAs(programs);
        Set<Integer> reports = Set.copyOf(RuleTests.lines(new LogPlaceholderMismatchRule(), source));
        List<String> errors = new ArrayList<>();
        for (int index = 0; index < events.size(); index++) {
            ILoggingEvent event = events.get(index);
            int arguments = event.getArgumentArray() == null ? 0 : event.getArgumentArray().length;
            String message = event.getMessage();
            int slots = (message.length() - message.replace("{}", "").length()) / 2;
            boolean wrong = event.getFormattedMessage().contains("{}") || slots < arguments;
            if (wrong != reports.contains((int) HEADER.lines().count() + index + 1)) {
                errors.add(programs.get(index) + " slots=" + slots + " arguments=" + arguments);
            }
        }
        assertThat(errors).isEmpty();
    }

    public static List<Case> conditional() {
        return List.of(
                new Case(1, "if(a){e.addArgument(status); }else{e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a){e.addArgument(status); }if(!a){e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "boolean flag=a; if(flag){e.addArgument(status); }if(!a){e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a){e.addArgument(status); }if(!a){return; }e.log(TEMPLATE);"),
                new Case(0, "if(a){e.addArgument(status); }if(a){return; }e.log(TEMPLATE);"),
                new Case(1, "if(a&&b){e.addArgument(status); }else{e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a||b){e.addArgument(status); }else{e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a){e.setMessage(TEMPLATE); e.addArgument(status); }else{e.setMessage(\"done\"); }e.log();"),
                new Case(2, "if(a){e.setMessage(TEMPLATE); e.addArgument(status); }else{e.setMessage(\"{}\"); }e.addArgument(status); e.log();"),
                new Case(1, "if(a){e.addArgument(status); e.setMessage(TEMPLATE); }else{e.setMessage(\"{}\"); e.addArgument(status); }e.log();"),
                new Case(2, "if(a){e.setMessage(TEMPLATE); }else{e.setMessage(\"{} {}\"); }e.addArgument(status).addArgument(status).log();"),
                new Case(1, "if(!a){return; }if(a){e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a){e.addArgument(status); }if(a){e.log(TEMPLATE); }"),
                new Case(0, "if(a){e.addArgument(status); }if(!a){e.log(TEMPLATE); }"),
                new Case(1, "if(a){e.addKeyValue(\"k\", status); }e.log(TEMPLATE, status);"),
                new Case(1, "if(a){e.setCause(problem); }else{e.setCause(other); }e.log(TEMPLATE, status);"),
                new Case(1, "if(a){e.addArgument(status); e.addArgument(problem); }else{e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(2, "if(a){e.setCause(problem); e.addArgument(other); }else{e.addArgument(status); }e.log(TEMPLATE, status);"),
                new Case(1, "if(a){e.setMessage(OP); }else{e.setMessage(\"unused\"); }e.setMessage(TEMPLATE).addArgument(status).log();"),
                new Case(1, "if(a){add(e, status); }else{e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a){e.addArgument(()->status); }else{e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a==false){e.addArgument(status); }if(a){e.addArgument(status); }e.log(TEMPLATE);"),
                new Case(1, "if(a){e.addArgument(status); }if(a||b){if(!a){e.addArgument(status); }e.log(TEMPLATE); }"),
                new Case(1, "if(a){e.addArgument(status); }if(b){e.addArgument(status); }if(a&&!b){e.log(TEMPLATE); }"));
    }

    @Test
    public void checksOnlyCombinationsThatReachTheSameEvent() {
        String header = HEADER.replace("Throwable other)", "Throwable other, boolean a, boolean b)");
        for (Case example : conditional()) {
            for (int slots = 0; slots <= 3; slots++) {
                String program = example.program(slots);
                String source = header + "LoggingEventBuilder e = log.atWarn(); " + program + "\n    }\n}\n";
                assertThat(RuleTests.lines(new LogPlaceholderMismatchRule(), source))
                        .as(program).hasSize(slots == example.count() ? 0 : 1);
            }
        }
    }

    @Test
    public void aMissingSlotOnOnlyOnePathIsConditional() {
        String header = HEADER.replace("Throwable other)", "Throwable other, boolean a, boolean b)");
        String source = header + """
                        LoggingEventBuilder e = log.atWarn();
                        if (a) {
                            e.addArgument(status);
                        }
                        e.log("{}");
                    }
                }
                """;
        assertThat(RuleTests.check(new LogPlaceholderMismatchRule(), source)).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isEqualTo(ru.akvine.zond.enums.Confidence.SUSPICION);
            assertThat(issue.message()).contains("На одном из путей");
        });
    }
}
