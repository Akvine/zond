package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.LoggerWrongClassRule;
import ru.akvine.zond.rules.exceptions.GenericExceptionRule;
import ru.akvine.zond.rules.exceptions.LogAndRethrowRule;
import ru.akvine.zond.rules.exceptions.LostStackTraceInLogRule;
import ru.akvine.zond.rules.logical.LogPlaceholderMismatchRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ExceptionReportingPrecisionTest {
    @Test
    public void onlyLoggerConfigurationIsExempt() {
        String code = """
                class MonitorTest {
                    @Test public void captures() {
                        Logger recorder = (Logger) LoggerFactory.getLogger(Service.class);
                        recorder.addAppender(capture);
                        recorder.detachAppender(capture);
                        Logger category = (Logger) LoggerFactory.getLogger(Service.class);
                        category.setLevel(DEBUG);
                        category.info("mistake");
                        LoggerFactory.getLogger(Other.class).setLevel(TRACE);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LoggerWrongClassRule(), code)).containsExactly(6);
    }

    @Test
    public void framesCauseAndMessageHaveDifferentDiagnosticContent() {
        String code = """
                class Service {
                    public void call() {
                        try { run(); } catch (Exception ex) {
                            log.error("{} {}", ex.getMessage(), ex.getStackTrace());
                            log.error("{}", ex.getMessage(), ex.getCause());
                            if (ex.getMessage() != null) { log.error(ex.getMessage()); }
                            if (!(ex instanceof Known)) { log.error(ex.getMessage()); }
                            if (ex instanceof Known || flag) { log.error(ex.getMessage()); }
                            if (ex instanceof Known) { log.error(ex.getMessage()); }
                            log.error("{} {}", ex.getMessage(), other.getStackTrace());
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new LostStackTraceInLogRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 5, 6, 7, 8, 10);
        assertThat(findings.get(0).message()).contains("массив кадров");
        assertThat(findings.get(0).confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(findings.get(1).message()).contains("getCause");
        assertThat(findings.getLast().message()).contains("без его стека");
    }

    @Test
    public void throwableIsNotASubstitutionAndPrimitiveArraysAreNotVarargs() {
        String code = """
                @Slf4j class Handler {
                    public void run(byte[] bytes, Object[] objects) {
                        try { call(); } catch (Exception failure) {
                            log.error("failed {}", failure);
                            log.error("failed {}", "job", failure);
                            log.info("{} {}", bytes);
                            log.info("{} {}", objects);
                            log.info("escaped \\\\{}");
                            log.info("path \\\\\\\\{}");
                            log.info("path \\\\\\\\{}", "file");
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogPlaceholderMismatchRule(), code)).containsExactly(4, 6, 9);
    }

    @Test
    public void aSharedLogIsNeededWhereTheHandlerDoesNotRethrow() {
        String code = """
                class Store {
                    public void read(boolean silent) {
                        try { load(); } catch (Exception e) {
                            log.error("failed", e);
                            if (silent) { return; }
                            throw new IllegalStateException(e);
                        }
                        try { other(); } catch (Exception e) {
                            log.error("other", e);
                            throw new IllegalStateException(e);
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new LogAndRethrowRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 9);
        assertThat(findings.getFirst().message()).contains("части путей", "локальной");
        assertThat(findings.getLast().message()).doesNotContain("локальной");
    }

    @Test
    public void retryContractIsForcedOnlyWhenTheOriginalExceptionCanEscape() {
        String code = """
                class Retry {
                    public interface Task<T> { T run() throws Exception; }
                    public <T> T execute(Task<T> task) throws Exception {
                        for (;;) {
                            try { return task.run(); }
                            catch (Exception e) { if (last()) { throw e; } }
                        }
                    }
                    public void handled(Task<String> task) throws Exception {
                        try { task.run(); } catch (Exception e) { return; }
                    }
                    public void translated(Task<String> task) throws Exception {
                        try { task.run(); } catch (Exception e) { throw new IllegalStateException(e); }
                    }
                    public void nested(Task<String> task) throws Exception {
                        Task<String> action = () -> task.run();
                    }
                }
                """;
        assertThat(RuleTests.lines(new GenericExceptionRule(), code)).containsExactly(9, 12, 15);
    }

    @Test
    public void genericExceptionUsedAsAnInstantiationGuard() {
        String code = """
                class Helper {
                    private Helper() { throw new RuntimeException("no instances"); }
                    public static void work() { throw new RuntimeException("failed"); }
                }
                class State {
                    private State() { throw new RuntimeException("bad state"); }
                    public int size() { return 1; }
                }
                """;
        GenericExceptionRule rule = new GenericExceptionRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(3, 6);
        assertThat(RuleTests.check(rule, Path.of("src/test/java/Fixture.java"), code))
                .extracting(Violation::confidence).containsOnly(Confidence.SUSPICION);
    }
}
