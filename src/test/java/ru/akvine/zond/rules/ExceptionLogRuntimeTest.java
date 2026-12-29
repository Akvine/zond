package ru.akvine.zond.rules;

import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import ru.akvine.zond.rules.exceptions.LogAndRethrowRule;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ExceptionLogRuntimeTest {
    private static final String PROGRAM = """
            class Client {
                public void run(org.slf4j.Logger log, org.slf4j.Marker marker, String value, Throwable other) {
                    try {
                        work();
                    } catch (RuntimeException ex) {
                        Object[] args = {value, ex};
                        Object[] wrong = {ex, value};
                        Throwable failure = ex;
                        %s
                        %s
                    }
                }
            }
            """;

    @TempDir
    public Path folder;

    @Test
    public void actualThrowableIdentityDeterminesIfTheStackTraceIsPreserved() throws Exception {
        List<String> programs = List.of(
                "log.error(\"fail\", ex);",
                "log.error(\"{} {}\", ex, value);",
                "log.error(\"{}\", ex, other);",
                "log.error(marker, \"fail\", ex);",
                "log.error(marker, \"{} {}\", ex, value);",
                "log.atError().setCause(ex).log(\"fail\");",
                "log.atError().setCause(other).log(\"{}\", ex.getMessage());",
                "log.atWarn().setMessage(\"fail\").setCause(ex).log();",
                "log.atWarn().setCause(ex).setCause(other).log(\"{}\", ex.getMessage());",
                "log.atInfo().log(\"fail\", ex);",
                "log.atInfo().addKeyValue(\"a\", ex).log(\"fail\");",
                "log.error(\"{}\", new Object[]{value, ex});",
                "log.error(\"{}\", new Object[]{ex, value});",
                "log.error(\"{}\", args);",
                "log.error(\"{} {}\", wrong);",
                "log.error(\"fail\", failure);",
                "log.error(\"{} {}\", failure, value);",
                "log.error(\"fail\", new IllegalStateException(ex));",
                "log.error(\"fail\", new IllegalStateException(ex.getMessage()));",
                "log.atError().setCause(new RuntimeException(ex)).log(\"fail\");",
                "log.atError().setCause(new RuntimeException()).log(\"fail\");",
                "log.error(\"fail\", (Throwable) ex);",
                "log.error(\"{}\", (Object) new Object[]{ex});",
                "log.atWarn().addArgument(value).setCause(ex).log(\"{}\");",
                "log.atWarn().addArgument(ex).addArgument(value).log(\"{} {}\");",
                "log.warn(\"{}\", value, ex);",
                "log.warn(ex.getMessage());",
                "log.atError().addArgument(ex).log(\"fail\");",
                "log.atError().addArgument(value).addArgument(ex).log(\"{}\");",
                "log.atError().setCause(ex).log(\"{}\", other);",
                "log.atError().setCause(other).log(\"{}\", ex);",
                "log.atError().setCause(ex).setCause(null).log(\"fail\");");
        List<Boolean> results = observe(programs);
        assertThat(results).hasSameSizeAs(programs);
        List<String> mismatches = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            String program = programs.get(i);
            boolean loses = !RuleTests.check(new LostExceptionCauseRule(),
                    PROGRAM.formatted(program, "throw new IllegalStateException();")).isEmpty();
            boolean repeats = !RuleTests.check(new LogAndRethrowRule(),
                    PROGRAM.formatted(program, "throw ex;")).isEmpty();
            if (loses == results.get(i) || repeats != results.get(i)) {
                mismatches.add((results.get(i) ? "stack " : "no stack ") + program);
            }
        }
        assertThat(mismatches).isEmpty();
    }

    public List<Boolean> observe(List<String> programs) throws Exception {
        RuntimeException ex = new RuntimeException("fixture");
        String source = """
                import org.slf4j.Logger;
                import org.slf4j.Marker;
                public class DisclosureProbe {
                    public static void run(Logger log, Marker marker, String value, Throwable other, RuntimeException ex) {
                        Object[] args = {value, ex};
                        Object[] wrong = {ex, value};
                        Throwable failure = ex;
                        %s
                    }
                }
                """.formatted(String.join("\n", programs));
        Marker marker = MarkerFactory.getDetachedMarker("fixture");
        return RuntimeLogProbe.execute(folder, source, (type, logger) ->
                type.getMethod("run", org.slf4j.Logger.class, Marker.class, String.class, Throwable.class, RuntimeException.class)
                        .invoke(null, logger, marker, "status", new RuntimeException("other"), ex))
                .stream().map(event -> contains(event.getThrowableProxy(), ex)).toList();
    }

    public static boolean contains(IThrowableProxy proxy, Throwable target) {
        for (IThrowableProxy current = proxy; current != null; current = current.getCause()) {
            if (current instanceof ThrowableProxy throwable && throwable.getThrowable() == target) {
                return true;
            }
        }
        return false;
    }
}
