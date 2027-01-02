package ru.akvine.zond.cli;

import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.config.ZondSettings;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.loaders.GitChangedFiles;
import ru.akvine.zond.loaders.HashChangedFiles;
import ru.akvine.zond.loaders.MavenClasspathResolver;
import ru.akvine.zond.printers.PrinterFactory;
import ru.akvine.zond.printers.ReportFormatter;
import ru.akvine.zond.printers.RuleListFormatter;
import ru.akvine.zond.printers.RuleListWriter;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.TransactionOnPrivateMethodRule;
import ru.akvine.zond.services.RuleCatalog;
import ru.akvine.zond.services.Scanner;
import ru.akvine.zond.ui.UiScanProgress;
import ru.akvine.zond.ui.UiServer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static org.assertj.core.api.Assertions.assertThat;

class ScanRunnerTest {
    // Пункты главного меню
    private static final String SCAN = "1";
    private static final String SETTINGS = "3";
    private static final String RULES = "4";
    private static final String EXIT = "5";

    // Пустая строка в выборе папки - отказ от выбора
    private static final String CANCEL = "";

    @TempDir
    Path dir;

    @TempDir
    Path configDir;

    // Настройки правил (zond.rule.*), с которыми создается приложение
    private RuleSettings ruleSettings = RuleSettings.empty();

    // Настройки zond.scan.<вид файлов> из app.properties
    private final MockEnvironment environment = new MockEnvironment();

    private List<Rule> rules = List.of(new TransactionOnPrivateMethodRule());

    // С чем была открыта страница в браузере; в тестах она не открывается, запоминается только вызов
    private boolean pageOpened;
    private Path pagePath;
    private int pagePort;
    private SessionSettings pageSettings;

    @BeforeEach
    public void setUp() throws IOException {
        Files.writeString(dir.resolve("Bad.java"), """
                class Bad {
                    @Transactional
                    private void save() {}
                }
                """);
    }

    @Test
    public void scansFolderChosenInMenuAndWritesReportFromSettings() throws IOException {
        Path report = dir.resolve("settings-report.txt");
        ScanRunner runner = runner(report.toString(), "\"" + dir + "\"", SCAN, EXIT);

        runner.run(new DefaultApplicationArguments());

        assertThat(Files.readString(report)).contains("Найдено проблем: 1");
        assertThat(runner.getExitCode()).isEqualTo(1);
    }

    @Test
    public void asksForFolderWhenScanStartedWithoutOne() {
        Path report = dir.resolve("settings-report.txt");
        ScanRunner runner = runner(report.toString(), CANCEL, SCAN, dir.toString(), EXIT);

        runner.run(new DefaultApplicationArguments());

        assertThat(report).exists();
        assertThat(runner.getExitCode()).isEqualTo(1);
    }

    @Test
    public void reportArgumentOverridesSettings() {
        Path fromSettings = dir.resolve("settings-report.txt");
        Path fromArgument = dir.resolve("argument-report.txt");
        ScanRunner runner = runner(fromSettings.toString());

        runner.run(new DefaultApplicationArguments("--path=" + dir, "--report=" + fromArgument));

        assertThat(fromArgument).exists();
        assertThat(fromSettings).doesNotExist();
    }

    @Test
    public void stopsWhenInputEnds() {
        ScanRunner runner = runner("");

        runner.run(new DefaultApplicationArguments());

        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    public void wrongMenuItemIsAskedAgain() {
        ScanRunner runner = runner("", CANCEL, "9", "abc", EXIT);

        runner.run(new DefaultApplicationArguments());

        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    public void settingsChangedInMenuAreSavedAndApplied() throws IOException {
        Path config = configDir.resolve("app.properties");
        Files.writeString(config, """
                # мои настройки
                zond.report.path=old.txt
                other.property=1
                """);
        Path reports = dir.resolve("reports");

        ScanRunner runner = runner(dir.resolve("old.txt").toString(),
                dir.toString(),
                SETTINGS,
                "1", reports.toString(),       // папка для отчета
                "2", "3",                      // формат: xlsx
                "3",                           // тесты: не сканировать
                "4", "1",                      // минимальный уровень: CRITICAL
                "5", "2",                      // минимальная уверенность: PROBABLE
                "6", "1", "jr:1, jr:999999", "4", // отключить правило, неизвестное пропускается
                "7", "generated, *Dto.java",   // исключенные пути
                "8", "1", Integer.toString(FileKind.values().length + 1), // миграции БД: не проверять
                "9", "2",                      // единица времени: секунды
                "10", "много", "-2", "500", "4", // потоки: неверный ввод спрашивается заново
                "11", "3",                     // изменения рабочей копии
                "не ветка", "origin/main",     // с чем сравнивать: неверный ввод спрашивается заново
                "12",
                SCAN, EXIT);

        runner.run(new DefaultApplicationArguments());

        assertThat(Files.readAllLines(config)).containsExactly(
                "# мои настройки",
                "zond.report.path=" + reports.resolve("old.xlsx").toString().replace('\\', '/'),
                "other.property=1",
                "zond.rules.disabled=jr:1",
                "zond.rules.min-level=CRITICAL",
                "zond.rules.min-confidence=PROBABLE",
                "zond.progress.time-unit=s",
                "zond.scan.skip-tests=true",
                "zond.scan.threads=4",
                "zond.scan.changed-only=true",
                "zond.scan.include-impacted=false",
                "zond.scan.branch=",
                "zond.scan.changed-since=origin/main",
                "zond.scan.exclude=generated, *Dto.java",
                "zond.scan.sql=false",
                "zond.scan.build-files=true",
                "zond.scan.docker=true",
                "zond.scan.config=true",
                "zond.scan.messages=true",
                "zond.scan.logging=true",
                "zond.scan.kubernetes=true",
                "zond.scan.ci=true",
                "zond.scan.protobuf=true",
                "zond.scan.nosql=true",
                "zond.scan.openapi=true",
                "zond.scan.sensitive-files=true");
        // Единственное правило отключено - проблем нет, отчет лежит в новой папке
        assertThat(reports.resolve("old.xlsx")).exists();
        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    public void disabledRuleCanBeEnabledBack() throws IOException {
        ScanRunner runner = runner("",
                CANCEL,
                SETTINGS,
                "6", "1", "TransactionOnPrivateMethodRule", "2", "jr:1", "4",
                "12",
                EXIT);

        runner.run(new DefaultApplicationArguments());

        assertThat(Files.readAllLines(configDir.resolve("app.properties"))).contains("zond.rules.disabled=");
    }

    @Test
    public void exportsRuleListNextToReports() throws IOException {
        ScanRunner runner = runner(dir.resolve("report.txt").toString(),
                CANCEL, RULES, "1", "2", "3", "4", EXIT);

        runner.run(new DefaultApplicationArguments("--disable=jr:1"));

        assertThat(Files.readString(dir.resolve("zond-rules.txt")))
                .contains("Всего правил: 1, активно: 0, отключено: 1")
                .contains("jr:1  TransactionOnPrivateMethodRule  [отключено]");
        try (InputStream input = Files.newInputStream(dir.resolve("zond-rules.xlsx"));
             Workbook workbook = new XSSFWorkbook(input)) {
            Sheet sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("Код");
            assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("jr:1");
            assertThat(sheet.getRow(1).getCell(5).getStringCellValue()).isEqualTo("отключено");
        }
    }

    @Test
    public void minLevelArgumentHidesLessSevereRules() {
        // Единственное правило понижено до MAJOR - при пороге CRITICAL оно не запускается
        ruleSettings = RuleSettings.of(Map.of("jr-1.level", "MAJOR"));
        ScanRunner runner = runner("");
        runner.run(new DefaultApplicationArguments("--path=" + dir, "--min-level=CRITICAL"));
        assertThat(runner.getExitCode()).isZero();

        // Уровня BLOCKER больше нет: старая настройка читается как CRITICAL, а не как ошибка
        ScanRunner oldSetting = runner("");
        oldSetting.run(new DefaultApplicationArguments("--path=" + dir, "--min-level=BLOCKER"));
        assertThat(oldSetting.getExitCode()).isZero();
    }

    @Test
    public void disableArgumentSwitchesRuleOff() {
        ScanRunner runner = runner("");

        runner.run(new DefaultApplicationArguments("--path=" + dir, "--disable=jr:1"));

        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    public void onlyArgumentRunsNamedRule() {
        ScanRunner everything = runner("");
        everything.run(new DefaultApplicationArguments("--path=" + dir));

        ScanRunner selected = runner("");
        selected.run(new DefaultApplicationArguments("--path=" + dir, "--only=jr:1"));

        // Единственное правило названо в --only: прогон заканчивается так же, как без параметра
        assertThat(selected.getExitCode()).isEqualTo(everything.getExitCode());
    }

    @Test
    public void privacyAcceptsAdditionalChecksAndRejectsMistypedNames() {
        ScanRunner selected = runner("");
        selected.run(new DefaultApplicationArguments("--path=" + dir, "--only=privacy,jr:1"));
        assertThat(selected.getExitCode()).isEqualTo(1);
        ScanRunner unknown = runner("");
        unknown.run(new DefaultApplicationArguments("--path=" + dir, "--only=privacy,misprinted"));
        assertThat(unknown.getExitCode()).isEqualTo(ScanExecutor.EXIT_ERROR);
    }

    @Test
    public void onlyArgumentWithUnknownRuleIsError() {
        ScanRunner runner = runner("");

        // Опечатка в коде правила оставила бы прогон без единого правила
        runner.run(new DefaultApplicationArguments("--path=" + dir, "--only=jr:99999"));

        assertThat(runner.getExitCode()).isEqualTo(ScanExecutor.EXIT_ERROR);
    }

    @Test
    public void excludeArgumentSkipsMatchingPaths() throws IOException {
        // Единственный файл с нарушением переносим в каталог, который исключаем
        Path generated = Files.createDirectories(dir.resolve("src/generated"));
        Files.move(dir.resolve("Bad.java"), generated.resolve("Bad.java"));

        ScanRunner everything = runner("");
        everything.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(everything.getExitCode()).isEqualTo(1);

        ScanRunner withoutGenerated = runner("");
        withoutGenerated.run(new DefaultApplicationArguments("--path=" + dir, "--exclude=generated"));
        assertThat(withoutGenerated.getExitCode()).isZero();
    }

    @Test
    public void skipTestsArgumentExcludesTestDirectories() throws IOException {
        // Единственный файл с нарушением переносим в каталог test
        Path test = Files.createDirectories(dir.resolve("src/test/java"));
        Files.move(dir.resolve("Bad.java"), test.resolve("Bad.java"));

        // Правило о коде приложения к тестам не применяется: тесты проверяют только правила для тестов
        ScanRunner testRulesOnly = runner("");
        testRulesOnly.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(testRulesOnly.getExitCode()).isZero();

        environment.setProperty("zond.scan.test-rules-only", "false");
        ScanRunner withTests = runner("");
        withTests.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(withTests.getExitCode()).isEqualTo(1);

        ScanRunner withoutTests = runner("");
        withoutTests.run(new DefaultApplicationArguments("--path=" + dir, "--skip-tests"));
        assertThat(withoutTests.getExitCode()).isZero();
    }

    @Test
    public void threadsArgumentRunsScanInParallel() {
        ScanRunner parallel = runner("");
        parallel.run(new DefaultApplicationArguments("--path=" + dir, "--threads=4"));
        assertThat(parallel.getExitCode()).isEqualTo(1);

        // 0 - по числу ядер процессора
        ScanRunner allCores = runner("");
        allCores.run(new DefaultApplicationArguments("--path=" + dir, "--threads=0"));
        assertThat(allCores.getExitCode()).isEqualTo(1);
    }

    @Test
    public void wrongThreadsArgumentIsAnError() {
        ScanRunner notNumber = runner("");
        notNumber.run(new DefaultApplicationArguments("--path=" + dir, "--threads=many"));
        assertThat(notNumber.getExitCode()).isEqualTo(2);

        ScanRunner negative = runner("");
        negative.run(new DefaultApplicationArguments("--path=" + dir, "--threads=-1"));
        assertThat(negative.getExitCode()).isEqualTo(2);

        // Предел защищает от опечатки: тысяча потоков проверку не ускорит
        ScanRunner tooMany = runner("");
        tooMany.run(new DefaultApplicationArguments("--path=" + dir, "--threads=1000"));
        assertThat(tooMany.getExitCode()).isEqualTo(2);
    }

    @Test
    public void changedOnlyOutsideGitRepositoryComparesWithPreviousScan() throws IOException {
        Assumptions.assumeTrue(new GitChangedFiles().find(dir, "").isEmpty(), "временная папка лежит в репозитории git");
        // Прошлой проверки не было: сравнивать не с чем, поэтому проверяется все
        ScanRunner first = runner("");
        first.run(new DefaultApplicationArguments("--path=" + dir, "--changed-only"));
        assertThat(first.getExitCode()).isEqualTo(1);
        assertThat(configDir.resolve("snapshots")).isNotEmptyDirectory();

        // С тех пор ничего не меняли: старая находка больше не показывается
        ScanRunner unchanged = runner("");
        unchanged.run(new DefaultApplicationArguments("--path=" + dir, "--changed-only"));
        assertThat(unchanged.getExitCode()).isZero();

        // Файл изменили - его находка видна снова. Точка отсчета git здесь ни при чем и проверке не мешает
        Files.writeString(dir.resolve("Bad.java"), Files.readString(dir.resolve("Bad.java")) + "// правка\n");
        ScanRunner edited = runner("");
        edited.run(new DefaultApplicationArguments("--path=" + dir, "--changed-since=main"));
        assertThat(edited.getExitCode()).isEqualTo(1);

        // Без режима проверяется все, а запомненные хеши не трогаются
        ScanRunner everything = runner("");
        everything.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(everything.getExitCode()).isEqualTo(1);
    }

    @Test
    public void savedBranchEnablesCommittedFilesAndCliCanReplaceIt() {
        environment.setProperty("zond.scan.changed-only", "false");
        environment.setProperty("zond.scan.branch", " feature/orders ");
        environment.setProperty("zond.scan.changed-since", "main");

        runner("").run(new DefaultApplicationArguments("--ui"));
        assertThat(pageSettings.isChangedOnly()).isTrue();
        assertThat(pageSettings.getBranch()).isEqualTo("feature/orders");
        assertThat(pageSettings.getChangedSince()).isEqualTo("main");

        runner("").run(new DefaultApplicationArguments("--ui", "--branch=origin/заказ+1", "--changed-since=release/2"));
        assertThat(pageSettings.isChangedOnly()).isTrue();
        assertThat(pageSettings.getBranch()).isEqualTo("origin/заказ+1");
        assertThat(pageSettings.getChangedSince()).isEqualTo("release/2");
    }

    @Test
    public void includeImpactedCanBeOverriddenForOneRun() {
        environment.setProperty("zond.scan.include-impacted", "true");
        runner("").run(new DefaultApplicationArguments("--ui", "--branch=feature/orders"));
        assertThat(pageSettings.isIncludeImpacted()).isTrue();
        runner("").run(new DefaultApplicationArguments("--ui", "--changed-only", "--include-impacted=false"));
        assertThat(pageSettings.isIncludeImpacted()).isFalse();
        runner("").run(new DefaultApplicationArguments("--ui", "--changed-only", "--include-impacted"));
        assertThat(pageSettings.isIncludeImpacted()).isTrue();
    }

    @Test
    public void branchArgumentSelectsAutomaticBaseUnlessSpecified() {
        runner("").run(new DefaultApplicationArguments("--ui", "--branch=feature/orders"));
        assertThat(pageSettings.isChangedOnly()).isTrue();
        assertThat(pageSettings.getBranch()).isEqualTo("feature/orders");
        assertThat(pageSettings.getChangedSince()).isEmpty();
    }

    @Test
    public void explicitFullScanClearsSavedBranchAndBase() {
        environment.setProperty("zond.scan.branch", "feature/stale");
        environment.setProperty("zond.scan.changed-since", "origin/main");
        environment.setProperty("zond.scan.changed-only", "true");

        runner("").run(new DefaultApplicationArguments("--ui", "--changed-only=false"));

        assertThat(pageSettings.isChangedOnly()).isFalse();
        assertThat(pageSettings.getBranch()).isEmpty();
        assertThat(pageSettings.getChangedSince()).isEmpty();
    }

    @Test
    public void invalidBranchArgumentNeverSilentlyScansAllFiles() {
        for (String value : List.of("--branch", "--branch=--help", "--branch=bad branch", "--branch=main~1",
                "--changed-only=maybe")) {
            ScanRunner invalid = runner("");
            invalid.run(new DefaultApplicationArguments("--ui", value));
            assertThat(invalid.getExitCode()).as(value).isEqualTo(2);
            assertThat(pageOpened).isFalse();
        }
    }

    @Test
    public void menuCanPickTheRepositoryWhenOpeningBranchSelectionAndPersistBothNames() throws IOException {
        Assumptions.assumeTrue(GitChangedFiles.run(dir, "--version").isPresent());
        assertThat(GitChangedFiles.run(dir, "init", "-q")).isPresent();
        assertThat(GitChangedFiles.run(dir, "symbolic-ref", "HEAD", "refs/heads/main")).isPresent();
        assertThat(GitChangedFiles.run(dir, "-c", "user.name=Zond", "-c", "user.email=zond@example.org",
                "commit", "--allow-empty", "--no-gpg-sign", "-m", "base")).isPresent();
        assertThat(GitChangedFiles.run(dir, "branch", "feature/orders")).isPresent();

        Path report = configDir.resolve("branch.txt");
        ScanRunner branch = runner(report.toString(), CANCEL, SETTINGS, "11", "2", dir.toString(),
                "1", "2", "12", SCAN, EXIT);
        branch.run(new DefaultApplicationArguments());

        assertThat(branch.getExitCode()).isZero();
        assertThat(report).exists();
        assertThat(Files.readAllLines(configDir.resolve("app.properties"))).contains(
                "zond.scan.changed-only=true", "zond.scan.branch=feature/orders", "zond.scan.changed-since=main");
        assertThat(GitChangedFiles.run(dir, "symbolic-ref", "--short", "HEAD").map(String::trim)).contains("main");
    }

    @Test
    public void menuCanReturnFromBranchModeToAllFiles() throws IOException {
        environment.setProperty("zond.scan.branch", "feature/stale");
        environment.setProperty("zond.scan.changed-since", "main");
        ScanRunner full = runner("", dir.toString(), SETTINGS, "11", "1", "12", SCAN, EXIT);
        full.run(new DefaultApplicationArguments());

        assertThat(full.getExitCode()).isEqualTo(1);
        assertThat(Files.readAllLines(configDir.resolve("app.properties"))).contains(
                "zond.scan.changed-only=false", "zond.scan.branch=", "zond.scan.changed-since=");
    }

    @Test
    public void wrongGitReferenceStopsTheRun() {
        ScanRunner wrongReference = runner("");
        wrongReference.run(new DefaultApplicationArguments("--path=" + dir, "--changed-since=--upload-pack"));
        assertThat(wrongReference.getExitCode()).isEqualTo(2);
    }

    @Test
    public void fileKindsAreSwitchedOffBySettingsAndArguments() throws IOException {
        // Правило для Java находок не даст: нарушение остается только в SQL-файле
        Files.delete(dir.resolve("Bad.java"));
        Files.writeString(dir.resolve("V1__init.sql"), "drop table old_table;\n");
        rules = List.of(new SqlDestructiveStatementRule());

        ScanRunner everything = runner("");
        everything.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(everything.getExitCode()).isEqualTo(1);

        ScanRunner byArgument = runner("");
        byArgument.run(new DefaultApplicationArguments("--path=" + dir, "--scan-sql=false"));
        assertThat(byArgument.getExitCode()).isZero();

        // Другой вид файлов на SQL не влияет
        ScanRunner otherKind = runner("");
        otherKind.run(new DefaultApplicationArguments("--path=" + dir, "--scan-docker=false"));
        assertThat(otherKind.getExitCode()).isEqualTo(1);

        environment.setProperty("zond.scan.sql", "false");
        ScanRunner bySetting = runner("");
        bySetting.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(bySetting.getExitCode()).isZero();

        // Аргумент важнее настройки
        ScanRunner argumentWins = runner("");
        argumentWins.run(new DefaultApplicationArguments("--path=" + dir, "--scan-sql"));
        assertThat(argumentWins.getExitCode()).isEqualTo(1);

        environment.setProperty("zond.scan.sql", "нет");
        ScanRunner wrong = runner("");
        wrong.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(wrong.getExitCode()).isEqualTo(2);
    }

    @Test
    public void minConfidenceArgumentHidesLessCertainFindings() {
        // Единственное правило дает находки с уверенностью "вероятно"
        ScanRunner all = runner("");
        all.run(new DefaultApplicationArguments("--path=" + dir, "--min-confidence=probable"));
        assertThat(all.getExitCode()).isEqualTo(1);

        ScanRunner confirmedOnly = runner("");
        confirmedOnly.run(new DefaultApplicationArguments("--path=" + dir, "--min-confidence=CONFIRMED"));
        assertThat(confirmedOnly.getExitCode()).isZero();

        ScanRunner wrong = runner("");
        wrong.run(new DefaultApplicationArguments("--path=" + dir, "--min-confidence=sure"));
        assertThat(wrong.getExitCode()).isEqualTo(2);

        ScanRunner wrongUnit = runner("");
        wrongUnit.run(new DefaultApplicationArguments("--path=" + dir, "--time-unit=minutes"));
        assertThat(wrongUnit.getExitCode()).isEqualTo(2);
    }

    @Test
    public void unknownMinLevelIsAnError() {
        ScanRunner runner = runner("");

        runner.run(new DefaultApplicationArguments("--path=" + dir, "--min-level=HIGH"));

        assertThat(runner.getExitCode()).isEqualTo(2);
    }

    @Test
    public void ruleLevelFromSettingsIsApplied() throws IOException {
        // Единственное правило понижено до INFO - при пороге MAJOR оно не запускается
        ruleSettings = RuleSettings.of(Map.of("jr-1.level", "info"));
        ScanRunner hidden = runner("");
        hidden.run(new DefaultApplicationArguments("--path=" + dir, "--min-level=MAJOR"));
        assertThat(hidden.getExitCode()).isZero();

        Path report = dir.resolve("level-report.txt");
        ScanRunner shown = runner(report.toString());
        shown.run(new DefaultApplicationArguments("--path=" + dir));
        assertThat(Files.readString(report)).contains("[INFO]").doesNotContain("[CRITICAL]");
    }

    @Test
    public void mistakeInRuleSettingsIsAnError() {
        ruleSettings = RuleSettings.of(Map.of("jr-999999.level", "INFO"));
        ScanRunner runner = runner("");

        runner.run(new DefaultApplicationArguments("--path=" + dir));

        assertThat(runner.getExitCode()).isEqualTo(2);
    }

    @Test
    public void uiArgumentOpensPageInsteadOfScanning() {
        Path report = dir.resolve("settings-report.txt");
        ScanRunner runner = runner(report.toString());

        runner.run(new DefaultApplicationArguments("--ui", "--ui-port=0", "--path=" + dir));

        assertThat(pageOpened).isTrue();
        assertThat(pagePath).isEqualTo(dir);
        assertThat(pagePort).isZero();
        assertThat(report).doesNotExist();
        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    public void uiFromSettingsOpensPageOnPortFromSettings() {
        environment.setProperty("zond.ui.enabled", "true");
        environment.setProperty("zond.ui.port", "9100");
        ScanRunner runner = runner("");

        runner.run(new DefaultApplicationArguments());

        assertThat(pageOpened).isTrue();
        assertThat(pagePath).isNull();
        assertThat(pagePort).isEqualTo(9100);
    }

    @Test
    public void uiFromSettingsIsSwitchedOffByArgument() {
        environment.setProperty("zond.ui.enabled", "true");
        Path report = dir.resolve("settings-report.txt");
        ScanRunner runner = runner(report.toString());

        runner.run(new DefaultApplicationArguments("--ui=false", "--path=" + dir));

        assertThat(pageOpened).isFalse();
        assertThat(report).exists();
        assertThat(runner.getExitCode()).isEqualTo(1);
    }

    @Test
    public void pageIsNotOpenedByDefault() {
        ScanRunner runner = runner("", EXIT);

        runner.run(new DefaultApplicationArguments());

        assertThat(pageOpened).isFalse();
        assertThat(runner.getExitCode()).isZero();
    }

    // Порт проверяется и без --ui: опечатка в настройках видна сразу, а не в день, когда страницу включат
    @Test
    public void wrongUiPortIsAnError() {
        ScanRunner runner = runner("");

        runner.run(new DefaultApplicationArguments("--path=" + dir, "--ui-port=99999"));

        assertThat(pageOpened).isFalse();
        assertThat(runner.getExitCode()).isEqualTo(2);
    }

    private ScanRunner runner(String reportPath, String... inputLines) {
        Queue<String> input = new ArrayDeque<>(List.of(inputLines));
        ConsoleInput consoleInput = new ConsoleInput() {
            @Override
            public String readLine(String prompt) {
                return input.poll();
            }
        };

        RuleCatalog catalog = new RuleCatalog(rules, ruleSettings);
        ConsoleMenu menu = new ConsoleMenu(consoleInput);
        FolderPicker folderPicker = new FolderPicker(consoleInput);
        RuleListFormatter ruleListFormatter = new RuleListFormatter();
        ScanExecutor executor = new ScanExecutor(
                new Scanner(
                        new FileSystemSourceLoader(),
                        new FileSystemConfigLoader(),
                        new FileSystemTextFileLoader(),
                        rules,
                        (number, total, rule) -> {},
                        ruleSettings),
                new PrinterFactory(new ReportFormatter()),
                new MavenClasspathResolver(configDir.resolve("repository")),
                new GitChangedFiles(),
                new HashChangedFiles(configDir.resolve("snapshots")));
        MainMenu mainMenu = new MainMenu(
                menu,
                folderPicker,
                new SettingsMenu(menu, consoleInput, folderPicker, catalog,
                        new SettingsStore(configDir.resolve("app.properties").toString())),
                new RulesMenu(menu, catalog, ruleListFormatter, new RuleListWriter(ruleListFormatter)),
                executor);
        // Настоящая страница открыла бы браузер и ждала бы нажатия «Завершить»
        UiServer uiServer = new UiServer(executor, catalog, new ReportFormatter(), new UiScanProgress()) {
            @Override
            public int serve(SessionSettings settings, Path initialPath, int port) {
                pageOpened = true;
                pagePath = initialPath;
                pagePort = port;
                pageSettings = settings;
                return ScanExecutor.EXIT_OK;
            }
        };
        return new ScanRunner(
                executor, mainMenu, new ZondSettings(reportPath, "", "", "", "", "", "", environment), catalog, uiServer);
    }

    @Test
    public void buildClasspathIsAvailableToUiAndCommandLineSessions() throws Exception {
        Path file = dir.resolve("build classpath.txt");
        ScanRunner runner = runner("");
        runner.run(new DefaultApplicationArguments("--ui=true", "--path=" + dir, "--classpath-file=" + file,
                "--auto-classpath=false"));
        assertThat(pageSettings.getClasspathFile()).isEqualTo(file);
        assertThat(pageSettings.isAutoClasspath()).isFalse();
    }

    @Test
    public void explicitEmptyPathCannotStartAnUnrequestedScanOfTheCurrentDirectory() {
        Path report = dir.resolve("blank-path.txt");
        for (String option : List.of("--path", "--path=", "--path=   ", "   ")) {
            ScanRunner runner = runner(report.toString());
            runner.run(new DefaultApplicationArguments(option));
            assertThat(runner.getExitCode()).as(option).isEqualTo(ScanExecutor.EXIT_ERROR);
            assertThat(report).doesNotExist();
        }
    }
}
