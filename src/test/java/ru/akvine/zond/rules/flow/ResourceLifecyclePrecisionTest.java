package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.resources.UseAfterCloseRule;
import ru.akvine.zond.rules.support.Nodes;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.USE_AFTER_CLOSE;

public class ResourceLifecyclePrecisionTest {
    @TempDir
    public Path root;

    public List<SourceFile> load(String body) throws IOException {
        Files.writeString(root.resolve("ReaderCases.java"), "import java.io.*; public class ReaderCases {\n" + body + "}");
        return new FileSystemSourceLoader().load(root, p -> true, List.of(), 1).sources();
    }

    @Test
    public void resourceRuleReportsOnlyFirstUseOfTheClosedIdentity() throws IOException {
        List<SourceFile> sources = load("""
                public void copy(Reader source) throws IOException {
                    Reader alias = source;
                    alias.close();
                    source.read();
                    alias.read();
                }
                public void reopen(Reader source, Reader other) throws IOException {
                    Reader alias = source;
                    source.close();
                    source = other;
                    source.read();
                    alias.read();
                }
                public void noOp() throws IOException {
                    ByteArrayInputStream in = new ByteArrayInputStream(new byte[8]);
                    in.close();
                    in.read();
                    StringWriter out = new StringWriter();
                    out.close();
                    out.write("ok");
                }
                """);
        List<Violation> violations = new UseAfterCloseRule().checkProject(sources);
        assertThat(violations).extracting(Violation::line).containsExactlyInAnyOrder(5, 13);
        assertThat(violations).extracting(Violation::ruleCode).containsOnly("jr:440");
    }

    @Test
    public void helperPropagatesClosureOnlyWhenTheOriginalArgumentIsAlwaysClosed() throws IOException {
        List<SourceFile> sources = load("""
                public static void finish(Reader reader) throws IOException {
                    Reader alias = reader;
                    alias.close();
                }
                public static void conditional(Reader reader, boolean flag) throws IOException {
                    if (flag) { reader.close(); }
                }
                public static void replace(Reader reader, Reader other) throws IOException {
                    reader = other;
                    reader.close();
                }
                public void use(Reader source) throws IOException {
                    finish(source);
                    source.read();
                }
                public void uncertain(Reader source, boolean flag) throws IOException {
                    conditional(source, flag);
                    source.read();
                }
                public void independent(Reader source, Reader other) throws IOException {
                    replace(source, other);
                    source.read();
                    other.read();
                }
                """);
        assertThat(new UseAfterCloseRule().checkProject(sources)).extracting(Violation::line)
                .containsExactlyInAnyOrder(15, 24);
    }

    @Test
    public void jdbcAndChannelGuardsSelectTheClosedBranchOnly() throws IOException {
        List<SourceFile> sources = load("""
                public void database(java.sql.Connection db) throws java.sql.SQLException {
                    if (db.isClosed()) {
                        db.commit();
                    } else {
                        db.rollback();
                    }
                }
                public void channel(java.nio.channels.FileChannel channel) throws IOException {
                    if (channel.isOpen()) {
                        channel.read(null);
                    } else {
                        channel.write(null);
                    }
                }
                public void custom(Custom object) {
                    if (object.isClosed()) {
                        object.read();
                    }
                }
                public static class Custom {
                    public boolean isClosed() { return true; }
                    public void read() {}
                }
                """);
        assertThat(new UseAfterCloseRule().checkProject(sources)).extracting(Violation::line)
                .containsExactlyInAnyOrder(4, 13);
    }

    @Test
    public void closingAllReachableBranchesIsRequiredAndTryWithResourcesClosesAtExit() throws IOException {
        List<SourceFile> sources = load("""
                public int automatic(Reader reader) throws IOException {
                    try (reader) {
                        reader.read();
                    }
                    return reader.read();
                }
                public int aliasResource(Reader reader) throws IOException {
                    try (Reader alias = reader) {
                        alias.read();
                    }
                    return reader.read();
                }
                public int all(Reader reader, boolean flag) throws IOException {
                    Reader alias = reader;
                    if (flag) { reader.close(); } else { alias.close(); }
                    return reader.read();
                }
                public int some(Reader reader, boolean flag) throws IOException {
                    if (flag) { reader.close(); }
                    return reader.read();
                }
                public int early(Reader reader, boolean flag) throws IOException {
                    if (flag) { reader.close(); return 1; }
                    return reader.read();
                }
                public void reopen(Channel channel) {
                    channel.close();
                    channel.open();
                    channel.read();
                }
                public static class Channel {
                    public void close() {}
                    public void open() {}
                    public void read() {}
                }
                """);
        List<FlowAnalysis.Located> findings = FlowAnalysis.of(sources).findings(Set.of(USE_AFTER_CLOSE));
        assertThat(findings).extracting(error -> Nodes.enclosingCallable(error.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString())
                .containsExactlyInAnyOrder("automatic", "aliasResource", "all");
    }
}
