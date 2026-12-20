package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CheckedExceptionExitPrecisionTest {
    @Test
    public void actualTypeAndClosestRollbackRuleWinOverBroadSignature() {
        String body = """
                class Storage {
                    @Transactional(rollbackFor = IOException.class)
                    public void single() throws IOException, SQLException { throw new IOException(); }
                    @Transactional(rollbackFor = IOException.class)
                    public void broad() throws Exception { throw new FileNotFoundException(); }
                    @Transactional(rollbackFor = Exception.class, noRollbackFor = FileNotFoundException.class)
                    public void excluded() throws IOException { throw new FileNotFoundException(); }
                    @Transactional(rollbackFor = IOException.class)
                    public void partial(boolean flag) throws IOException, SQLException {
                        if (flag) { throw new IOException(); }
                        throw new SQLException();
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), body);
        assertThat(findings).extracting(Violation::line).containsExactly(6, 8);
        assertThat(findings.getFirst().message()).contains("FileNotFoundException");
        assertThat(findings.getLast().message()).contains("SQLException").doesNotContain("IOException");
    }

    @Test
    public void localHelpersAndFinallyDetermineWhichExitEscapes() {
        String body = """
                class Storage {
                    private void read() throws Exception { throw new FileNotFoundException(); }
                    private void safe() throws Exception { return; }
                    @Transactional public void caught() throws Exception {
                        try { read(); } catch (IOException expected) {}
                    }
                    @Transactional public void path() throws Exception { read(); }
                    @Transactional public void safeDelegate() throws Exception { safe(); }
                    @Transactional public void swallowed() throws IOException {
                        try { throw new IOException(); } finally { return; }
                    }
                    @Transactional public void replaced() throws Exception {
                        try { read(); } finally { throw new IllegalStateException(); }
                    }
                    @Transactional public void conditional(boolean flag) throws Exception {
                        try { read(); } finally { if (flag) { return; } }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), body);
        assertThat(findings).extracting(Violation::line).containsExactly(7, 15);
        assertThat(findings).allMatch(issue -> issue.message().contains("FileNotFoundException"));
    }

    @Test
    public void aDeferredCheckedExceptionAndAnUncheckedSubclassDoNotExitTheFactory() {
        String body = """
                class RetryFailed extends RuntimeException {}
                class Tasks {
                    @Transactional public Callable<String> later() throws Exception {
                        return () -> { throw new IOException(); };
                    }
                    @Transactional public void unchecked() throws Exception { throw new RetryFailed(); }
                    @Transactional public void escapes() throws Exception { throw new IOException(); }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalRollbackForCheckedExceptionRule(), body)).containsExactly(7);
    }

    @Test
    public void rethrowKeepsOriginalTypesThroughNestedCatchAndMultiCatch() {
        String body = """
                class Storage {
                    private void read() throws IOException { throw new FileNotFoundException(); }
                    @Transactional(rollbackFor = IOException.class)
                    public void nested() throws Exception {
                        try {
                            try { read(); } catch (Exception inner) { throw inner; }
                        } catch (Exception outer) { throw outer; }
                    }
                    @Transactional(rollbackFor = IOException.class)
                    public void partial(boolean flag) throws Exception {
                        try {
                            if (flag) { throw new SQLException(); }
                            read();
                        } catch (IOException | SQLException failure) { throw failure; }
                    }
                    @Transactional public void absent() throws IOException {
                        if (false) { throw new IOException(); }
                    }
                    @Transactional(rollbackFor = IOException.class)
                    public void replaced() throws Exception {
                        try { read(); } catch (Exception failure) {
                            failure = new SQLException();
                            throw failure;
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new TransactionalRollbackForCheckedExceptionRule(), body);
        assertThat(findings).extracting(Violation::line).containsExactly(9, 19);
        assertThat(findings.getFirst().message()).contains("SQLException").doesNotContain("IOException |");
    }

    @Test
    public void resolvedIoContractIsMoreSpecificThanBroadThrowsAndCoversResourceInitialization(@TempDir Path temp)
            throws IOException {
        String body = """
                import java.io.*;
                import java.nio.file.*;
                class Importer {
                    @Transactional(rollbackFor = IOException.class)
                    public String read(Path path) throws Exception { return Files.readString(path); }
                    @Transactional public void caught(Path path) throws IOException {
                        try (InputStream input = Files.newInputStream(path)) { input.read(); }
                        catch (IOException expected) {}
                    }
                    @Transactional public String escaped(Path path) throws Exception { return Files.readString(path); }
                }
                """;
        Files.writeString(temp.resolve("Importer.java"), body);
        List<Violation> findings = new TransactionalRollbackForCheckedExceptionRule()
                .check(new FileSystemSourceLoader().load(temp).sources().getFirst());
        assertThat(findings).extracting(Violation::line).containsExactly(10);
        assertThat(findings.getFirst().message()).contains("IOException");
    }
}
