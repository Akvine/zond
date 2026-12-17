package ru.akvine.zond.rules;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.GitCommand;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.SqlTableWithoutPrimaryKeyRule;
import ru.akvine.zond.rules.support.MigrationHistory;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class ScanContextIndexesTest {
    @TempDir
    public Path directory;

    @Test
    public void buildsSchemaOnlyOnceAcrossParallelReadersAndKeepsModulesSeparate() throws Exception {
        TextFile shop = migration("shop", "create table users (order_id bigint);");
        TextFile admin = migration("admin", "create table users (role_id bigint);");
        ScanContext root = new ScanContext(directory, List.of(), List.of(), List.of(shop, admin));
        ScanContext orders = root.forModule(List.of(), List.of(), List.of(shop));
        ScanContext roles = root.forModule(List.of(), List.of(), List.of(admin));
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<DbSchema>> results = IntStream.range(0, 20)
                    .mapToObj(index -> pool.submit(() -> DbSchema.of(orders))).toList();
            DbSchema schema = results.getFirst().get(10, TimeUnit.SECONDS);
            for (Future<DbSchema> result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isSameAs(schema);
            }
            assertThat(schema.find("users").orElseThrow().find("order_id")).isPresent();
            assertThat(DbSchema.of(roles).find("users").orElseThrow().find("order_id")).isEmpty();
            assertThat(DbSchema.of(roles).find("users").orElseThrow().find("role_id")).isPresent();
            assertThatThrownBy(() -> schema.tables().clear()).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> schema.find("users").orElseThrow().columns().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    public void protectsTheFileListUsedByTheCachedSchema() {
        List<TextFile> files = new ArrayList<>();
        files.add(migration("shop", "create table users (id bigint);"));
        ScanContext context = new ScanContext(directory, List.of(), List.of(), files);
        DbSchema schema = DbSchema.of(context);
        files.clear();
        assertThat(context.textFiles()).hasSize(1).isSameAs(context.folderFiles());
        assertThatThrownBy(() -> context.textFiles().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(DbSchema.of(context)).isSameAs(schema);
    }

    @Test
    public void sharesProjectIndexBetweenModulesButNeverBetweenRuns() {
        ScanContext root = new ScanContext(directory, List.of(), List.of(), List.of());
        ScanContext part = root.forModule(List.of(), List.of(), List.of());
        ScanContext next = new ScanContext(directory, List.of(), List.of(), List.of());
        AtomicInteger builds = new AtomicInteger();
        assertThat(next).isEqualTo(root);
        assertThat(root.indexes().project(Integer.class, builds::incrementAndGet)).isOne();
        assertThat(part.indexes().project(Integer.class, builds::incrementAndGet)).isOne();
        assertThat(next.indexes().project(Integer.class, builds::incrementAndGet)).isEqualTo(2);
        assertThat(DbSchema.of(next)).isNotSameAs(DbSchema.of(root));
        assertThat(next).isEqualTo(root).hasSameHashCodeAs(root);
    }

    @Test
    public void refreshesHistoryWhenTheSameFileIsEditedBetweenScans() throws Exception {
        assumeTrue(GitCommand.run(directory, "--version").isPresent());
        assertThat(GitCommand.run(directory, "init", "-q")).isPresent();
        Path module = Files.createDirectory(directory.resolve("shop"));
        Path sql = Files.writeString(module.resolve("V1__users.sql"), "drop table users;\n");
        Files.writeString(directory.resolve(".gitignore"), "shop/V2__ignore.sql\n");
        assertThat(GitCommand.run(directory, "config", "diff.relative", "true")).isPresent();
        assertThat(GitCommand.run(directory, "add", ".")).isPresent();
        ProcessBuilder commit = GitCommand.command(directory, "-c", "user.name=Zond", "-c",
                "user.email=zond@example.invalid", "-c", "commit.gpgSign=false", "commit", "-q", "-m", "init");
        commit.environment().put("GIT_COMMITTER_DATE", "2020-01-10T10:00:00Z");
        assertThat(commit.start().waitFor()).isZero();

        SqlDestructiveStatementRule rule = new SqlDestructiveStatementRule();
        assertThat(rule.checkContext(context(module, sql))).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.INFO);
        Path ignored = Files.writeString(module.resolve("V2__ignore.sql"), "drop table ignored;\n");
        assertThat(rule.checkContext(context(module, ignored))).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.MAJOR);
        Files.writeString(sql, "drop table orders;\n");
        assertThat(rule.checkContext(context(module, sql))).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.MAJOR);
        assertThat(GitCommand.run(directory, "add", ".")).isPresent();
        commit.environment().remove("GIT_COMMITTER_DATE");
        assertThat(commit.start().waitFor()).isZero();
        assertThat(rule.checkContext(context(module, sql))).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.MAJOR);
    }

    @Test
    public void primaryKeyRuleUsesTheSameHistoryAsOtherModules() throws IOException {
        Path sql = Files.writeString(directory.resolve("V1__users.sql"), "create table users (id bigint);");
        ScanContext root = context(directory, sql);
        Path tracked = sql.toRealPath();
        root.indexes().project(MigrationHistory.History.class,
                () -> new MigrationHistory.History(Set.of(tracked)));
        ScanContext module = root.forModule(List.of(), List.of(), root.textFiles());
        SqlTableWithoutPrimaryKeyRule rule = new SqlTableWithoutPrimaryKeyRule();
        assertThat(rule.checkContext(module)).extracting(Violation::errorLevel).containsExactly(ErrorLevel.INFO);
        assertThat(rule.checkContext(context(directory, sql))).extracting(Violation::errorLevel)
                .containsExactly(ErrorLevel.MINOR);
    }

    @Test
    public void severityChangePreservesEvidenceAndThePath() {
        Path file = directory.resolve("V1__users.sql");
        Violation before = new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, "jr:290", "drop", file, 1, "drop")
                .withEvidence(new FindingEvidence(FindingEvidence.Kind.SYNTAX, 4, "SQL"))
                .withSteps(List.of(new Violation.Step(file, 1, "SQL", 0)));
        Violation after = MigrationHistory.soften(new MigrationHistory.History(Set.of(file)), List.of(before))
                .getFirst();
        assertThat(after.errorLevel()).isEqualTo(ErrorLevel.INFO);
        assertThat(after.evidence()).isEqualTo(before.evidence());
        assertThat(after.steps()).isEqualTo(before.steps());
    }

    @Test
    public void identicalSignaturesDoNotShareTransactionMarksAcrossScans() {
        MethodDeclaration manual = StaticJavaParser.parseMethodDeclaration("void save() { connection.commit(); }");
        MethodDeclaration regular = StaticJavaParser.parseMethodDeclaration("void save() { repository.save(); }");
        for (int i = 0; i < 2; i++) {
            assertThat(TransactionScopes.hasManualTransaction(manual)).isTrue();
            assertThat(TransactionScopes.hasManualTransaction(regular)).isFalse();
        }
    }

    public TextFile migration(String module, String sql) {
        return new TextFile(directory.resolve(module).resolve("V1__users.sql"), List.of(sql), TextFileType.SQL);
    }

    public ScanContext context(Path root, Path sql) throws IOException {
        return new ScanContext(root, List.of(), List.of(),
                List.of(new TextFile(sql, Files.readAllLines(sql), TextFileType.SQL)));
    }
}
