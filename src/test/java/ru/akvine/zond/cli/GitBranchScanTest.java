package ru.akvine.zond.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.loaders.GitBranches;
import ru.akvine.zond.loaders.GitChangedFiles;
import ru.akvine.zond.loaders.GitComparison;
import ru.akvine.zond.loaders.HashChangedFiles;
import ru.akvine.zond.loaders.MavenClasspathResolver;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.PathExclusions;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.printers.PrinterFactory;
import ru.akvine.zond.printers.ReportFormatter;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.logical.IncompatibleProtoFieldRule;
import ru.akvine.zond.rules.logical.InvalidProtoFieldNumberRule;
import ru.akvine.zond.rules.logical.MongoSortDirectionRule;
import ru.akvine.zond.rules.logical.RenumberedProtoMemberRule;
import ru.akvine.zond.rules.logical.RequiredOpenApiInputRule;
import ru.akvine.zond.rules.logical.SqlBreakingChangeRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.TransactionOnPrivateMethodRule;
import ru.akvine.zond.rules.logical.UnreservedProtoRemovalRule;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.services.Scanner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class GitBranchScanTest {
    private static final String FEATURE = "feature/счета+v2";
    private static final String BAD = "class %s { @Transactional private void save() {} }";

    @TempDir
    public Path temp;
    private Path repository;
    private Path module;

    @BeforeEach
    public void createProject() throws IOException {
        assumeTrue(GitChangedFiles.run(temp, "--version").isPresent());
        repository = Files.createDirectory(temp.resolve("проект с пробелами"));
        module = Files.createDirectory(repository.resolve("core"));
        git("init", "--quiet", "--initial-branch=main");
        git("config", "user.name", "Test");
        git("config", "user.email", "test@example.invalid");
        git("config", "commit.gpgSign", "false");
        Files.writeString(module.resolve("Common.java"), BAD.formatted("Common"));
        Files.writeString(module.resolve("Old.java"), BAD.formatted("Old"));
        Files.writeString(module.resolve("Removed.java"), BAD.formatted("Removed"));
        Files.writeString(module.resolve("Edited.java"), "class Edited {}");
        commit("Initial");
        git("tag", "base-version");
    }

    public String git(String... args) {
        return GitChangedFiles.run(repository, args).orElseThrow(() ->
                new AssertionError("git " + String.join(" ", args))).strip();
    }

    public void commit(String message) {
        git("add", "-A");
        git("commit", "-q", "-m", message);
    }

    public void createFeature() throws IOException {
        git("checkout", "-qb", FEATURE);
        Files.writeString(module.resolve("Edited.java"), BAD.formatted("Edited"));
        Files.writeString(module.resolve("Новое имя.java"), BAD.formatted("NewFile"));
        Files.move(module.resolve("Old.java"), module.resolve("Renamed.java"));
        Files.delete(module.resolve("Removed.java"));
        Files.writeString(repository.resolve("Other.java"), BAD.formatted("Other"));
        commit("Change files");
        Files.writeString(module.resolve("V1__choice.sql"), "drop table old_table;\n");
        commit("Add SQL");
    }

    public ScanExecutor executor(Rule... rules) {
        return new ScanExecutor(new Scanner(
                new FileSystemSourceLoader(), new FileSystemConfigLoader(), new FileSystemTextFileLoader(),
                List.of(rules), (number, total, rule) -> {}, RuleSettings.empty()),
                new PrinterFactory(new ReportFormatter()), new MavenClasspathResolver(temp.resolve("maven")),
                new GitChangedFiles(), new HashChangedFiles(temp.resolve("hashes")));
    }

    @Test
    public void comparesBranchesFromForkPointWithoutMixingWorktreeOrOtherModules() throws IOException {
        createFeature();
        git("checkout", "-q", "main");
        Files.writeString(module.resolve("OnlyOnMain.java"), BAD.formatted("Main"));
        commit("New on main");
        Files.writeString(module.resolve("Staged.java"), BAD.formatted("Staged"));
        git("add", "core/Staged.java");
        Files.writeString(module.resolve("Edited.java"), "class WorktreeOnly {}");
        Files.writeString(module.resolve("Local.java"), BAD.formatted("Local"));
        String before = git("status", "--porcelain=v1");
        String tip = git("rev-parse", "HEAD");
        GitComparison selection = GitComparison.between(module, FEATURE, "");
        assertThat(selection.base()).isEqualTo("main");
        assertThat(selection.ancestor()).isEqualTo(git("rev-parse", "base-version"));
        assertThat(selection.files()).containsExactlyInAnyOrder(Path.of("Edited.java"), Path.of("Новое имя.java"),
                Path.of("Renamed.java"), Path.of("V1__choice.sql"));

        Path report = temp.resolve("scan.txt");
        SessionSettings settings = SessionSettings.of(report, "", "INFO", false);
        settings.setBranch(FEATURE);
        ScanResult result = executor(new TransactionOnPrivateMethodRule(), new SqlDestructiveStatementRule())
                .run(module, settings, false);
        assertThat(result.root()).isEqualTo(module);
        assertThat(result.changedFilesCount()).isEqualTo(4);
        assertThat(result.violations()).extracting(Violation::file)
                .containsExactlyInAnyOrder(module.resolve("Renamed.java"), module.resolve("Новое имя.java"),
                        module.resolve("Edited.java"), module.resolve("V1__choice.sql"));
        assertThat(Files.readString(report)).contains(FEATURE, "main", "Renamed.java")
                .contains("Файлов разобрано для анализа", "Находки показаны только в измененных файлах: 4")
                .doesNotContain("zond-git-", "OnlyOnMain.java", "Staged.java", "Local.java");
        assertThat(git("status", "--porcelain=v1")).isEqualTo(before);
        assertThat(git("rev-parse", "HEAD")).isEqualTo(tip);
        assertThat(git("branch", "--show-current")).isEqualTo("main");
        assertThat(Files.readString(module.resolve("Edited.java"))).isEqualTo("class WorktreeOnly {}");
        assertThat(module.resolve("Renamed.java")).doesNotExist();
        assertThat(temp.resolve("hashes")).doesNotExist();
    }

    @Test
    public void usesRemoteRefsAndDetachedHeadWithoutRequiringAnOriginConnection() throws IOException {
        createFeature();
        git("update-ref", "refs/remotes/origin/feature/example", "HEAD");
        git("update-ref", "refs/remotes/origin/trunk", "main");
        git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/trunk");
        git("checkout", "--detach", "-q", "main");
        GitBranches.Catalog catalog = GitBranches.list(module).orElseThrow();
        assertThat(catalog.names()).contains(FEATURE, "main", "origin/feature/example", "origin/trunk")
                .doesNotContain("origin/HEAD");
        assertThat(catalog.current()).isEmpty();
        assertThat(catalog.defaultBase()).isEqualTo("origin/trunk");
        GitComparison diff = GitComparison.between(module, "origin/feature/example", "");
        assertThat(diff.commit()).isEqualTo(git("rev-parse", FEATURE));
        assertThat(diff.base()).isEqualTo("origin/trunk");
        assertThat(GitComparison.between(module, FEATURE, "base-version").files()).isEqualTo(diff.files());
    }

    @Test
    public void limitsSingleFileScanAndAcceptsAnExplicitUnicodeBase() throws IOException {
        String base = "релиз/ноябрь+2";
        git("branch", base);
        createFeature();
        git("checkout", "-q", "main");
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setChangedSince(base);
        Path selected = module.resolve("Edited.java");
        ScanExecutor executor = executor(new TransactionOnPrivateMethodRule());
        ScanResult result = executor.run(selected, settings, false);
        assertThat(result.root()).isEqualTo(selected);
        assertThat(result.changedFilesCount()).isOne();
        assertThat(result.violations()).extracting(Violation::file).containsExactly(selected);
        assertThat(executor.run(module.resolve("Common.java"), settings, false).filesCount()).isZero();
    }

    @Test
    public void fullyRevertedChangesDoNotTriggerAnalysis() throws IOException {
        git("checkout", "-qb", FEATURE);
        Files.writeString(module.resolve("Edited.java"), BAD.formatted("Edited"));
        commit("Edit");
        Files.writeString(module.resolve("Edited.java"), "class Edited {}");
        commit("Undo");
        assertThat(GitComparison.between(module, FEATURE, "main").files()).isEmpty();
    }

    @Test
    public void ignoresUncommittedChangesOnSelectedBranchAndHonorsExclusions() throws IOException {
        createFeature();
        Files.writeString(module.resolve("Edited.java"), "class Edited {}");
        Files.writeString(module.resolve("Dirty.java"), BAD.formatted("Dirty"));
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setExclusions(PathExclusions.parse("Renamed.java,Новое имя.java"));
        ScanResult result = executor(new TransactionOnPrivateMethodRule()).run(module, settings, false);
        assertThat(result.violations()).extracting(Violation::file).containsExactly(module.resolve("Edited.java"));
        assertThat(Files.readString(module.resolve("Edited.java"))).isEqualTo("class Edited {}");
    }

    @Test
    public void readsUnchangedCodeForProjectRulesButReportsOnlyChangedFile() throws IOException {
        git("checkout", "-qb", FEATURE);
        Files.writeString(module.resolve("Edited.java"), BAD.formatted("Edited"));
        commit("One file");
        ProjectProbe probe = new ProjectProbe();
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        ScanResult result = executor(probe).run(module, settings, false);
        assertThat(probe.paths).hasSize(4);
        assertThat(probe.paths).allSatisfy(path -> assertThat(path).doesNotExist());
        assertThat(result.violations()).extracting(Violation::file).containsExactly(module.resolve("Edited.java"));
    }

    @Test
    public void includeImpactedComparesTheSameCallerInBothCommitsWithoutSavingTheBase() throws IOException {
        Path caller = module.resolve("Caller.java");
        Path dao = module.resolve("Dao.java");
        Files.writeString(caller, """
                class Caller {
                    Dao dao;
                    void collect(int[] ids) { for (int id : ids) { dao.read(id); } }
                }
                """);
        Files.writeString(dao, "class Dao { int read(int id) { return id; } }");
        commit("Initial service");
        git("checkout", "-qb", FEATURE);
        Files.writeString(dao, """
                class Dao {
                    ItemRepository repository;
                    int read(int id) { return repository.findById(id); }
                }
                interface ItemRepository { int findById(int key); }
                """);
        commit("Add query");
        git("checkout", "-q", "main");
        Files.writeString(caller, "class WorktreeOnly {}");
        ScanExecutor executor = executor(new RepositoryCallInLoopRule(), new TransactionOnPrivateMethodRule());
        Path snapshot = Files.writeString(temp.resolve("baseline.txt"), "keep");
        Scanner scanner = (Scanner) org.springframework.test.util.ReflectionTestUtils.getField(executor, "scanner");
        org.springframework.test.util.ReflectionTestUtils.setField(scanner, "saveBaseline", snapshot.toString());
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setIncludeImpacted(true);
        ScanResult result = executor.run(module, settings, false);
        assertThat(result.changedFilesCount()).isOne();
        assertThat(result.violations()).singleElement().satisfies(issue -> {
            assertThat(issue.file()).isEqualTo(caller);
            assertThat(issue.evidence().origins()).extracting(FindingEvidence.Origin::file).containsOnly(dao);
            assertThat(issue.message()).contains("неизменённом файле");
        });
        assertThat(Files.readString(snapshot)).isEqualTo("keep");
        assertThat(Files.readString(caller)).isEqualTo("class WorktreeOnly {}");
        settings.setIncludeImpacted(false);
        assertThat(executor.run(module, settings, false).violations()).isEmpty();
    }

    @Test
    public void deletedOnlyChangeCanOrphanAnotherFileOnBranchOrWorkingTree() throws IOException {
        Path helper = module.resolve("Helper.java");
        Files.writeString(helper, "class Helper { int run() { return 1; } }");
        Files.writeString(module.resolve("Removed.java"), """
                class Removed {
                    public static void main(String[] args) { new Helper().run(); }
                }
                """);
        commit("One dependency");
        git("checkout", "-qb", FEATURE);
        Files.delete(module.resolve("Removed.java"));
        SessionSettings settings = new SessionSettings();
        settings.setChangedOnly(true);
        settings.setIncludeImpacted(true);
        ScanExecutor scan = executor(new UnusedClassRule());
        ScanResult pending = scan.run(module, settings, false);
        assertThat(pending.violations()).extracting(Violation::file).containsExactly(helper);
        commit("Remove only consumer");
        settings.setBranch(FEATURE);
        ScanResult committed = scan.run(module, settings, false);
        assertThat(committed.violations()).extracting(Violation::file).containsExactly(helper);
        assertThat(committed.changedFilesCount()).isZero();
        settings.setIncludeImpacted(false);
        assertThat(scan.run(module, settings, false).violations()).isEmpty();
    }

    @Test
    public void checksOldJpaAndRemovedJdbcReadersAtBranchPointWithoutUsingWorkingTree() throws IOException {
        Files.writeString(module.resolve("Edited.java"), """
                @Entity @Table(name="tasks") class Edited {
                    @Column(name="code") String before;
                }
                """);
        Files.writeString(module.resolve("Removed.java"), """
                class Removed {
                    void read(JdbcTemplate jdbc) {
                        jdbc.queryForList("select legacy from tasks");
                    }
                }
                """);
        commit("Clients before migration");
        git("checkout", "-qb", FEATURE);
        Files.delete(module.resolve("Removed.java"));
        Files.writeString(module.resolve("Edited.java"), """
                @Entity @Table(name="tasks") class Edited {
                    @Column(name="title") String current;
                }
                """);
        Files.writeString(module.resolve("V2__change.sql"), """
                alter table tasks rename column code to title;
                alter table tasks drop column legacy;
                """);
        commit("Change database and clients");
        Files.writeString(module.resolve("Edited.java"), "class LocalChanges {}");
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setChangedSince("main");
        ScanResult result = executor(new SqlBreakingChangeRule(), new SqlDestructiveStatementRule())
                .run(module, settings, false);
        assertThat(result.violations()).extracting(Violation::message).satisfiesExactly(
                rename -> assertThat(rename).contains("точке ответвления", "Edited.before", "Edited.current"),
                drop -> assertThat(drop).contains("точке ответвления", "Removed.java"));
        assertThat(Files.readString(module.resolve("Edited.java"))).isEqualTo("class LocalChanges {}");
    }

    @Test
    public void unchangedBranchDoesNotAnalyzeTheWholeRepository() {
        git("branch", "feature/empty");
        SessionSettings settings = new SessionSettings();
        settings.setBranch("feature/empty");
        ProjectProbe probe = new ProjectProbe();
        ScanResult result = executor(probe).run(repository, settings, false);
        assertThat(result.violations()).isEmpty();
        assertThat(result.changedFilesCount()).isZero();
        assertThat(result.insights().summary()).anyMatch(text -> text.contains("feature/empty"));
        assertThat(probe.paths).isEmpty();
    }

    @Test
    public void missingBranchOrRepositoryCannotFallBackToWholeProject() {
        assertThatThrownBy(() -> GitComparison.between(repository, "removed", "main"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("removed");
        assertThatThrownBy(() -> GitComparison.between(repository, "main", "missing"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("missing");
        assertThatThrownBy(() -> GitComparison.between(repository, "main", "main"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("базу");
        assertThatThrownBy(() -> GitComparison.between(repository, "--output=abc", "main"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(GitBranches.list(temp)).isEmpty();
        assertThatThrownBy(() -> GitComparison.between(temp, FEATURE, "main"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Git");
    }

    @Test
    public void keepsSeparateFingerprintsForEqualFindingsAndRestoresSummaryPaths() {
        Path staging = temp.resolve("snapshot");
        Path file = staging.resolve("Repeated.java");
        Violation first = new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, "jr:1", "probe", file, 1, "same");
        Violation second = first.withLevel(first.errorLevel());
        Map<Violation, ScanInsights.Detail> details = new IdentityHashMap<>();
        details.put(first, new ScanInsights.Detail("first", "new", "", "", ""));
        details.put(second, new ScanInsights.Detail("second", "known", "", "", ""));
        ScanInsights insights = new ScanInsights(List.of("Лимит " + file), details, List.of(), true);
        ScanResult scan = new ScanResult(staging, 1, 1, 0, List.of(first, second), 0, false, List.of(), 0,
                List.of(), 0, 1, insights);
        ScanResult result = new BranchReport(staging, module).restore(scan, module, "feature");
        assertThat(result.insights().partial()).isTrue();
        assertThat(result.insights().summary()).containsExactly("feature", "Лимит " + module.resolve("Repeated.java"));
        assertThat(result.violations()).extracting(finding -> result.insights().details().get(finding).fingerprint())
                .containsExactly("first", "second");
    }

    @Test
    public void restoresPathsInTraceEvidenceAndDetails() {
        Path staging = temp.resolve("snapshot");
        Path file = staging.resolve("target.java");
        Path source = staging.resolve("caller.java");
        FindingEvidence evidence = new FindingEvidence(FindingEvidence.Kind.RULE, 1, 3, 5, "",
                List.of(new FindingEvidence.Origin(source, 1)));
        Violation before = new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, "jr:1", "probe", file, 3, "message",
                null, List.of(new Violation.Step(source, 1, "read", 0)), evidence);
        ScanInsights.Detail detail = new ScanInsights.Detail("key", "new", "", "", "");
        ScanInsights insights = new ScanInsights(List.of(), Map.of(before, detail), List.of());
        ScanResult scan = new ScanResult(staging, 1, 1, 0, List.of(before), 0, false, List.of(source), 0,
                List.of(), 0, 1, insights);
        ScanResult result = new BranchReport(staging, module).restore(scan, module, "feature");
        Violation finding = result.violations().getFirst();
        assertThat(finding.steps().getFirst().file()).isEqualTo(module.resolve("caller.java"));
        assertThat(finding.evidence().origins().getFirst().file()).isEqualTo(module.resolve("caller.java"));
        assertThat(result.failedFiles()).containsExactly(module.resolve("caller.java"));
        assertThat(result.insights().details().get(finding)).isEqualTo(detail);
    }

    public static final class ProjectProbe extends AbstractRule implements ProjectRule {
        public final List<Path> paths = new ArrayList<>();

        @Override
        public List<Violation> checkProject(List<SourceFile> files) {
            files.forEach(source -> paths.add(source.path()));
            return files.stream().map(source -> violation(source, source.unit(), "test")).toList();
        }

        @Override
        public String code() {
            return "jr:1";
        }

        @Override
        public String description() {
            return "Проверка видимости проекта";
        }

        @Override
        public ErrorLevel errorLevel() {
            return ErrorLevel.MAJOR;
        }

        @Override
        public ErrorType errorType() {
            return ErrorType.LOGICAL;
        }
    }

    @Test
    public void comparesProtobufFieldsAtForkPointAndHonorsFileFilter() throws IOException {
        Path schemas = Files.createDirectories(module.resolve("src/main/proto"));
        Path contract = schemas.resolve("account.proto");
        String base = """
                syntax = "proto3";
                package ledger;
                message Account {
                    string id = 1;
                    int64 cents = 2;
                    string note = 3;
                    int64 old = 4;
                }
                """;
        Files.writeString(contract, base);
        Files.writeString(schemas.resolve("untouched.proto"), "message Invalid { optional string y = 0; }");
        commit("Initial schema");
        git("checkout", "-qb", FEATURE);
        Files.writeString(contract, """
                syntax = "proto3";
                package ledger;
                message Account {
                    string id = 8;
                    string cents = 2;
                    reserved 4;
                    reserved "old";
                }
                """);
        commit("Changed schema");
        git("checkout", "-q", "main");
        Files.writeString(contract, "message Local { optional int32 id = 0; }");
        commit("New main");
        Files.writeString(contract, "message Worktree {}");
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setChangedSince("main");
        ScanExecutor executor = executor(new InvalidProtoFieldNumberRule(), new RenumberedProtoMemberRule(),
                new UnreservedProtoRemovalRule(), new IncompatibleProtoFieldRule());
        for (Path target : List.of(module, contract)) {
            ScanResult scan = executor.run(target, settings, false);
            assertThat(scan.changedFilesCount()).isOne();
            assertThat(scan.violations()).extracting(Violation::ruleCode).containsExactlyInAnyOrder("jr:921", "jr:922", "jr:923");
            assertThat(scan.violations()).allMatch(issue -> issue.file().equals(contract));
            assertThat(scan.violations()).extracting(Violation::line).containsExactlyInAnyOrder(3, 4, 5);
        }
        settings.setScanned(FileKind.PROTOBUF, false);
        assertThat(executor.run(module, settings, false).violations()).isEmpty();
        assertThat(Files.readString(contract)).isEqualTo("message Worktree {}");
    }

    @Test
    public void scansOnlySelectedMongoScriptsFromTheBranch() throws IOException {
        Path script = module.resolve("init.mongo.js");
        Files.writeString(script, "db.orders.find().sort({name:1});");
        Files.writeString(module.resolve("untouched.mongosh"), "db.orders.find().sort({name:0});");
        commit("Initial scripts");
        git("checkout", "-qb", FEATURE);
        Files.writeString(script, "db.orders.find()\n  .sort({name:2});");
        Files.writeString(module.resolve("other.js"), "db.orders.find().sort({name:0});");
        commit("Changed scripts");
        git("checkout", "-q", "main");
        String worktree = "db.orders.find().sort({name:-1});";
        Files.writeString(script, worktree);
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setChangedSince("main");
        ScanExecutor executor = executor(new MongoSortDirectionRule());
        for (Path target : List.of(module, script)) {
            ScanResult scan = executor.run(target, settings, false);
            assertThat(scan.violations()).extracting(Violation::line).containsExactly(2);
            assertThat(scan.violations().get(0).file()).isEqualTo(script);
        }
        settings.setScanned(FileKind.NOSQL, false);
        assertThat(executor.run(module, settings, false).violations()).isEmpty();
        assertThat(Files.readString(script)).isEqualTo(worktree);
    }

    @Test
    public void comparesOpenApiAtForkPointWithoutSwitchingWorkingTree() throws IOException {
        Path contract = module.resolve("orders.json");
        String base = """
                {
                  "openapi":"3.1.1",
                  "info":{"title":"Orders","version":"1"},
                  "paths":{"/orders":{"post":{
                    "parameters":[
                      {"name":"q","in":"query","required":false,"schema":{"type":"number"}}
                    ],
                    "responses":{"200":{"description":"OK"}}
                  }}}
                }
                """;
        Files.writeString(contract, base);
        Files.writeString(module.resolve("ignored.json"), "{\"api\":{\"openapi\":\"3.1.1\"}}");
        commit("Initial rest contract");
        git("checkout", "-qb", FEATURE);
        Files.writeString(contract, base.replace("false", "true"));
        commit("Require search field");
        git("checkout", "-q", "main");
        Files.writeString(contract, base.replace("false", "true").replace("1.1", "1.0"));
        commit("Another main");
        Files.writeString(contract, "{\"local\":true}");
        SessionSettings settings = new SessionSettings();
        settings.setBranch(FEATURE);
        settings.setChangedSince("main");
        ScanExecutor executor = executor(new RequiredOpenApiInputRule());
        for (Path target : List.of(module, contract)) {
            ScanResult scan = executor.run(target, settings, false);
            assertThat(scan.changedFilesCount()).isOne();
            assertThat(scan.violations()).singleElement().satisfies(issue -> {
                assertThat(issue.ruleCode()).isEqualTo("jr:981");
                assertThat(issue.file()).isEqualTo(contract);
                assertThat(issue.line()).isEqualTo(6);
            });
        }
        settings.setScanned(FileKind.OPENAPI, false);
        assertThat(executor.run(module, settings, false).violations()).isEmpty();
        assertThat(Files.readString(contract)).isEqualTo("{\"local\":true}");
    }
}
