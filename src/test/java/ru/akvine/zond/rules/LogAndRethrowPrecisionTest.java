package ru.akvine.zond.rules;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.exceptions.LogAndRethrowRule;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

import static org.assertj.core.api.Assertions.assertThat;

public class LogAndRethrowPrecisionTest {
    private static String program(String handler) {
        return """
                class Service {
                    void run(boolean retry) {
                        try { work(); } catch (RuntimeException ex) {
                            %s
                        }
                    }
                }
                """.formatted(handler);
    }

    private List<Integer> repeated(String handler) {
        return RuleTests.lines(new LogAndRethrowRule(), program(handler));
    }

    @Test
    public void copyingTheMessageDoesNotPropagateTheOriginalStack() {
        String body = "log.error(\"failed\", ex); throw new ServiceException(ex.getMessage());";
        assertThat(repeated(body)).isEmpty();
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), program(body))).isEmpty();
        assertThat(repeated("log.error(ex.getMessage()); throw ex;")).isEmpty();
        assertThat(repeated("logger.warn(\"failed\", ex); throw new IllegalStateException();")).isEmpty();
        assertThat(repeated("log.debug(\"failed\", ex); throw ex;")).isEmpty();
    }

    @Test
    public void importedFactoryMayThrowTheOriginalOrDiscardIt(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("Failure.java"), """
                package app;
                public interface Failure {
                    static <T extends Throwable> RuntimeException propagate(Throwable error) throws T {
                        throw (T) error;
                    }
                    static RuntimeException translate(Throwable error) {
                        return new RuntimeException(error.getMessage());
                    }
                }
                """);
        Files.writeString(root.resolve("Service.java"), """
                package app;
                import static app.Failure.propagate;
                import static app.Failure.translate;
                class Service {
                    void work() {}
                    void retry() {
                        try { work(); } catch (RuntimeException ex) { log.error("failure", ex); throw propagate(ex); }
                    }
                    void other() {
                        try { work(); } catch (RuntimeException ex) { log.error("failure", ex); throw translate(ex); }
                    }
                }
                """);
        LoadResult load = new FileSystemSourceLoader().load(root, path -> true, List.of());
        SourceFile service = load.sources().stream()
                .filter(file -> file.path().endsWith("Service.java")).findFirst().orElseThrow();
        assertThat(new LogAndRethrowRule().check(service)).extracting(issue -> issue.line()).containsExactly(7);
    }

    @Test
    public void explicitStackTraceOfTheCaughtObjectCanAlsoBeLogged() {
        assertThat(repeated("logger.error(\"{} {}\", ex.getMessage(), ex.getStackTrace()); throw ex;"))
                .containsExactly(4);
        assertThat(repeated("logger.error(\"{}\", other.getStackTrace()); throw ex;")).isEmpty();
        assertThat(repeated("logger.error(\"{}\", ex.getStackTrace().length); throw ex;")).isEmpty();
    }

    @Test
    public void onlyPathsReachingBothLoggingAndRethrowCount() {
        assertThat(repeated("if (retry) { log.error(\"failed\", ex); return; } throw ex;")).isEmpty();
        assertThat(repeated("Runnable unused = () -> log.error(\"failed\", ex); throw ex;")).isEmpty();
        assertThat(repeated("log.error(\"failed\", ex); try { throw ex; } finally { return; }")).isEmpty();
        assertThat(repeated("if (retry) { log.error(\"failed\", ex); throw ex; }")).containsExactly(4);
    }

    @Test
    public void aliasWrappingAndReassignmentAreDistinguished() {
        assertThat(repeated("Throwable cause = ex; log.error(\"failed\", cause); throw ex;")).containsExactly(4);
        assertThat(repeated("log.warn(\"failed\", ex); throw new IllegalStateException(\"failed\", ex);"))
                .containsExactly(4);
        assertThat(repeated("log.error(\"failed\", ex); ex = new RuntimeException(); throw ex;")).isEmpty();
        assertThat(repeated("""
                IllegalStateException problem = new IllegalStateException();
                log.error("failed", ex);
                problem.initCause(ex);
                throw problem;
                """)).containsExactly(5);
    }
}
