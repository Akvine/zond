package ru.akvine.zond.rules;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.FormattedValues;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class LogBindingsPrecisionTest {
    private static final String SENTINEL = "fictional-test-sentinel";

    @Test
    public void renderedArgumentsMatchLogback() {
        LoggerContext context = new LoggerContext();
        ListAppender<ILoggingEvent> sink = new ListAppender<>();
        sink.setContext(context);
        context.start();
        sink.start();
        try {
            Logger log = context.getLogger("local.junit");
            log.setAdditive(false);
            log.addAppender(sink);
            Marker marker = MarkerFactory.getDetachedMarker("sample");
            String password = SENTINEL;
            String value = "status";
            Throwable error = new IllegalArgumentException();
            log.info("{}", password);
            log.info("{}", value, password);
            log.info("\\{}", password);
            log.info("\\\\{}", password);
            log.info(marker, "done", password);
            log.info(marker, "{}", password);
            log.info("{}", new Object[]{value, password});
            log.info("{}", (Object) new Object[]{value, password});
            log.error("{}", password, error);
            log.atInfo().addArgument(password).log("done");
            log.atInfo().addArgument(() -> password).log("{}");
            log.atInfo().addKeyValue("id", password).log("done");
            log.atInfo().setMessage(password).log();
            log.atInfo().setMessage(password).log("overridden");
            log.atInfo().addArgument(value).log("{}", password);
            log.atInfo().addArgument(value).log("{} {}", password);
            log.atInfo().addArgument(password);
            assertThat(sink.list).hasSize(16);
            List<Boolean> actual = sink.list.stream().map(LogBindingsPrecisionTest::recorded).toList();
            assertThat(actual).contains(true, false);
            List<Boolean> inferred = bindings("""
                    log.info("{}", password);
                    log.info("{}", value, password);
                    log.info("\\\\{}", password);
                    log.info("\\\\\\\\{}", password);
                    log.info(marker, "done", password);
                    log.info(marker, "{}", password);
                    log.info("{}", new Object[]{value, password});
                    log.info("{}", (Object) new Object[]{value, password});
                    log.error("{}", password, error);
                    log.atInfo().addArgument(password).log("done");
                    log.atInfo().addArgument(() -> password).log("{}");
                    log.atInfo().addKeyValue("id", password).log("done");
                    log.atInfo().setMessage(password).log();
                    log.atInfo().setMessage(password).log("overridden");
                    log.atInfo().addArgument(value).log("{}", password);
                    log.atInfo().addArgument(value).log("{} {}", password);
                    log.atInfo().addArgument(password);
                    """).stream().map(event -> containsValue(event.rendered())).toList();
            assertThat(inferred).isEqualTo(actual);
        } finally {
            sink.stop();
            context.stop();
        }
    }

    public static boolean recorded(ILoggingEvent event) {
        return event.getFormattedMessage().contains(SENTINEL) || event.getKeyValuePairs() != null
                && event.getKeyValuePairs().stream().anyMatch(pair -> SENTINEL.equals(pair.value));
    }

    public static boolean containsValue(List<LogBindings.Field> values) {
        return values.stream().anyMatch(field -> field.value().toString().contains("password"));
    }

    public static List<LogBindings> bindings(String body) {
        SourceFile source = RuleTests.parse(Path.of("Events.java"), """
                class Events {
                    public void emit(org.slf4j.Logger log, org.slf4j.Marker marker, String password,
                                     String value, Throwable error) {
                """ + body + "\n    }\n}");
        return source.nodesOf(MethodCallExpr.class).stream().flatMap(call -> LogBindings.of(call).stream()).toList();
    }

    @Test
    public void followsJdkFormatterIndicesAndPercents() {
        for (String pattern : List.of("%2$s", "%1$s", "%s", "%h", "%b", "%%s%n", "%2$s %<s",
                "%2$s %s", "%1$s %<s", "%2$s %h", "%1$.3s", "%% %n %2$s")) {
            String result = pattern.formatted(SENTINEL, "other");
            SourceFile source = RuleTests.parse(Path.of("Example.java"), """
                    class Example {
                        public String emit(String password, String value) {
                            return "%s".formatted(password, value);
                        }
                    }
                    """.formatted(pattern));
            MethodCallExpr call = source.nodesOf(MethodCallExpr.class).getFirst();
            assertThat(containsValue(FormattedValues.string(call).orElseThrow()))
                    .as("pattern %s", pattern).isEqualTo(result.contains("fic"));
        }
    }

    @Test
    public void distinguishesJdkLocaleFromAnApplicationFieldWithTheSameSpelling() {
        SourceFile source = RuleTests.parse(Path.of("Formatting.java"), """
                import java.util.Locale;
                import static java.util.Locale.CANADA;
                class Formatting {
                    public void emit(String password, String value, Locale loc) {
                        String.format(Locale.ROOT, "%1$s", value, password);
                        String.format(Locale.ENGLISH, "%2$s", value, password);
                        String.format(CANADA, "%1$s", value, password);
                        String.format(Locale.getDefault(), "%1$s", value, password);
                        String.format(java.util.Locale.forLanguageTag("fr"), "%2$s", value, password);
                        String.format(loc, "%1$s", password, value);
                        String.format(loc, "%2$s", password, value);
                    }
                }
                """);
        assertThat(arguments(source)).containsExactly(false, true, false, false, true, true, false);
        SourceFile custom = RuleTests.parse(Path.of("Application.java"), """
                class Application {
                    public static class Locale {
                        public static final String ROOT = "%2$s";
                    }
                    public void emit(String password) {
                        String.format(Locale.ROOT, "%2$s", password);
                    }
                }
                """);
        assertThat(arguments(custom)).containsExactly(true);
    }

    public static List<Boolean> arguments(SourceFile source) {
        return source.nodesOf(MethodCallExpr.class).stream()
                .flatMap(call -> FormattedValues.string(call).stream())
                .map(LogBindingsPrecisionTest::containsValue).toList();
    }
}
