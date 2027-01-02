package ru.akvine.zond.cli;

import ru.akvine.zond.config.RuleSelection;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;
import ru.akvine.zond.config.ZondSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.DurationUnit;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.GitBranches;
import ru.akvine.zond.loaders.GitChangedFiles;
import ru.akvine.zond.models.PathExclusions;
import ru.akvine.zond.printers.StatisticReportPrinter;
import ru.akvine.zond.services.RuleCatalog;
import ru.akvine.zond.ui.UiServer;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

@Component
@RequiredArgsConstructor
public class ScanRunner implements ApplicationRunner, ExitCodeGenerator {
    private static final String PATH_OPTION = "path";
    private static final String REPORT_OPTION = "report";
    private static final String DISABLE_OPTION = "disable";
    private static final String ONLY_OPTION = "only";
    private static final String MIN_LEVEL_OPTION = "min-level";
    private static final String SKIP_TESTS_OPTION = "skip-tests";
    private static final String CLASSPATH_OPTION = "classpath";
    private static final String CLASSPATH_FILE_OPTION = "classpath-file";
    private static final String EXCLUDE_OPTION = "exclude";
    private static final String THREADS_OPTION = "threads";
    private static final String AUTO_CLASSPATH_OPTION = "auto-classpath";
    private static final String MIN_CONFIDENCE_OPTION = "min-confidence";
    private static final String TIME_UNIT_OPTION = "time-unit";
    private static final String CHANGED_ONLY_OPTION = "changed-only";
    private static final String BRANCH_OPTION = "branch";
    private static final String CHANGED_SINCE_OPTION = "changed-since";
    private static final String STATISTIC_REPORT_OPTION = "statistic-report";
    private static final String UI_OPTION = "ui";
    private static final String UI_PORT_OPTION = "ui-port";
    private static final String RULES_SEPARATOR = ",";
    private static final String TRUE = "true";
    private static final String FALSE = "false";

    private final ScanExecutor scanExecutor;
    private final MainMenu mainMenu;
    private final ZondSettings settings;
    private final RuleCatalog ruleCatalog;
    private final UiServer uiServer;

    private int exitCode = ScanExecutor.EXIT_OK;

    @Override
    public void run(ApplicationArguments args) {
        // Ошибка в настройках: сканировать с неверным порогом хуже, чем не сканировать вовсе
        List<String> problems = ruleCatalog.findSettingsProblems();
        if (!problems.isEmpty()) {
            problems.forEach(problem -> System.err.println("Ошибка: " + problem));
            exitCode = ScanExecutor.EXIT_ERROR;
            return;
        }

        SessionSettings session;
        boolean ui;
        int uiPort;
        Path target;
        try {
            target = resolvePath(args);
            session = resolveSettings(args);
            ui = resolveUi(args);
            uiPort = resolveUiPort(args);
        } catch (IllegalArgumentException exception) {
            System.err.println("Ошибка: " + exception.getMessage());
            exitCode = ScanExecutor.EXIT_ERROR;
            return;
        }

        // Страница в браузере заменяет и меню, и разовый запуск: путь из аргумента на ней уже подставлен
        if (ui) {
            exitCode = uiServer.serve(session, target, uiPort);
            return;
        }
        // Путь передан аргументом - сканируем и выходим, без меню: так приложение запускают скрипты и CI
        exitCode = target != null ? scanExecutor.scan(target, session) : mainMenu.open(session);
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    // --path=... либо первый позиционный аргумент
    private Path resolvePath(ApplicationArguments args) {
        String value;
        if (args.containsOption(PATH_OPTION)) {
            value = optionValue(args, PATH_OPTION);
        } else if (!args.getNonOptionArgs().isEmpty()) {
            value = args.getNonOptionArgs().getFirst();
        } else {
            return null;
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Пустой путь сканирования. Для текущей папки укажите --path=.");
        }
        return Path.of(value);
    }

    // Аргументы важнее app.properties; правила из --disable=... добавляются к отключенным в файле
    private SessionSettings resolveSettings(ApplicationArguments args) {
        String report = optionValue(args, REPORT_OPTION);
        String disabledByArgument = optionValue(args, DISABLE_OPTION);
        String disabled = disabledByArgument == null
                ? settings.disabledRules()
                : settings.disabledRules() + RULES_SEPARATOR + disabledByArgument;
        String minLevel = optionValue(args, MIN_LEVEL_OPTION);

        SessionSettings session = SessionSettings.of(
                report == null ? settings.reportPath() : Path.of(report),
                disabled,
                minLevel == null ? settings.minLevel() : minLevel,
                resolveSkipTests(args));

        // --classpath=... заменяет библиотеки из zond.scan.classpath
        String classpath = optionValue(args, CLASSPATH_OPTION);
        session.setClasspath(classpath == null ? settings.classpath() : ZondSettings.parseClasspath(classpath));
        String export = optionValue(args, CLASSPATH_FILE_OPTION);
        session.setClasspathFile(export == null ? settings.classpathFile().orElse(null)
                : export.isBlank() ? null : Path.of(export.trim()));

        // Шаблоны из --exclude=... добавляются к заданным в zond.scan.exclude
        String excluded = optionValue(args, EXCLUDE_OPTION);
        session.setExclusions(PathExclusions.parse(
                excluded == null ? settings.exclude() : settings.exclude() + RULES_SEPARATOR + excluded));

        // --auto-classpath и --auto-classpath=true включают поиск библиотек, --auto-classpath=false отключает
        if (args.containsOption(AUTO_CLASSPATH_OPTION)) {
            String auto = optionValue(args, AUTO_CLASSPATH_OPTION);
            session.setAutoClasspath(auto == null || auto.isBlank() || Boolean.parseBoolean(auto.trim()));
        } else {
            session.setAutoClasspath(settings.autoClasspath());
        }

        String threads = optionValue(args, THREADS_OPTION);
        session.setThreads(SessionSettings.parseThreads(threads == null ? settings.threads() : threads));

        configureScope(args, session);

        for (FileKind kind : FileKind.values()) {
            session.setScanned(kind, resolveScanned(args, kind));
        }

        String minConfidence = optionValue(args, MIN_CONFIDENCE_OPTION);
        session.setMinConfidence(Confidence.parse(minConfidence == null ? settings.minConfidence() : minConfidence));

        String timeUnit = optionValue(args, TIME_UNIT_OPTION);
        session.setTimeUnit(DurationUnit.parse(timeUnit == null ? settings.timeUnit() : timeUnit));
        session.setTestRulesOnly(settings.testRulesOnly());

        session.setOnlyRules(resolveOnlyRules(args));

        String statisticReport = optionValue(args, STATISTIC_REPORT_OPTION);
        session.setStatisticReportFile(parseStatisticReport(statisticReport == null ? settings.statisticReportPath() : statisticReport));
        session.setTimingThresholds(settings.timingThresholds());
        return session;
    }

    // --only=jr:510,jr:511: запускаются только названные правила - чтобы проверить одно, не ждать все.
    // Опечатка в коде правила оставила бы прогон без единого правила и с пустым отчетом, поэтому это ошибка
    private String resolveOnlyRules(ApplicationArguments args) {
        String rules = optionValue(args, ONLY_OPTION);
        if (rules == null) {
            return "";
        }
        List<String> unknown = RuleSelection.unknown(rules, rule -> ruleCatalog.findCode(rule).isPresent());
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("В --only названы правила, которых нет: " + String.join(", ", unknown));
        }
        return rules;
    }

    // Цвета ячеек есть только в Excel, поэтому другого формата у этого отчета нет
    private Path parseStatisticReport(String value) {
        if (value.isBlank()) {
            return null;
        }
        if (!value.trim().toLowerCase(Locale.ROOT).endsWith(StatisticReportPrinter.EXTENSION)) {
            throw new IllegalArgumentException("Статистика по правилам пишется только в Excel: имя файла должно"
                    + " заканчиваться на " + StatisticReportPrinter.EXTENSION + ", а задано '" + value.trim() + "'");
        }
        return Path.of(value.trim());
    }

    // --scan-sql и --scan-sql=true включают проверку, --scan-sql=false отключает; без аргумента решает zond.scan.sql.
    // Вид файлов, о котором ничего не сказано, проверяется
    private boolean resolveScanned(ApplicationArguments args, FileKind kind) {
        String value = args.containsOption(kind.option()) ? optionValue(args, kind.option()) : settings.scanEnabled(kind);
        if (value == null || value.isBlank()) {
            return true;
        }
        String flag = value.trim();
        if (!TRUE.equalsIgnoreCase(flag) && !FALSE.equalsIgnoreCase(flag)) {
            throw new IllegalArgumentException("Настройка '" + kind.property() + "' принимает true или false, а задано '"
                    + flag + "'");
        }
        return Boolean.parseBoolean(flag);
    }

    // --skip-tests и --skip-tests=true включают пропуск, --skip-tests=false отменяет заданный в app.properties
    private boolean resolveSkipTests(ApplicationArguments args) {
        if (!args.containsOption(SKIP_TESTS_OPTION)) {
            return settings.skipTests();
        }
        String value = optionValue(args, SKIP_TESTS_OPTION);
        return value == null || value.isBlank() || Boolean.parseBoolean(value.trim());
    }

    // --ui и --ui=true открывают страницу в браузере, --ui=false отменяет заданное в app.properties;
    // без аргумента решает zond.ui.enabled
    private boolean resolveUi(ApplicationArguments args) {
        if (!args.containsOption(UI_OPTION)) {
            return settings.uiEnabled();
        }
        String value = optionValue(args, UI_OPTION);
        return value == null || value.isBlank() || Boolean.parseBoolean(value.trim());
    }

    // --ui-port=N важнее zond.ui.port. Порт проверяется и тогда, когда страница не нужна: опечатка в настройках
    // не должна ждать дня, когда страницу включат
    private int resolveUiPort(ApplicationArguments args) {
        String port = optionValue(args, UI_PORT_OPTION);
        return UiServer.parsePort(port == null ? settings.uiPort() : port);
    }

    public void configureScope(ApplicationArguments args, SessionSettings session) {
        String impacted = optionValue(args, "include-impacted");
        if (impacted != null && !impacted.isBlank() && !TRUE.equalsIgnoreCase(impacted.trim())
                && !FALSE.equalsIgnoreCase(impacted.trim())) {
            throw new IllegalArgumentException("--include-impacted принимает true или false");
        }
        session.setIncludeImpacted(args.containsOption("include-impacted")
                ? impacted == null || !FALSE.equalsIgnoreCase(impacted.trim()) : settings.includeImpacted());
        String changedOnly = optionValue(args, CHANGED_ONLY_OPTION);
        if (changedOnly != null && FALSE.equalsIgnoreCase(changedOnly.trim())) {
            // Полный запуск из CI должен работать и вне Git, даже если локально сохранена ветка.
            session.setChangedOnly(false);
            session.setChangedSince("");
            return;
        }
        if (changedOnly != null && !changedOnly.isBlank() && !TRUE.equalsIgnoreCase(changedOnly.trim())) {
            throw new IllegalArgumentException("--changed-only принимает true или false");
        }
        String branch = optionValue(args, BRANCH_OPTION);
        if (args.containsOption(BRANCH_OPTION) && (branch == null || branch.isBlank())) {
            throw new IllegalArgumentException("Укажите имя ветки, например --branch=feature/orders");
        }
        String since = optionValue(args, CHANGED_SINCE_OPTION);
        session.setChangedOnly(args.containsOption(CHANGED_ONLY_OPTION) || since != null || settings.changedOnly());
        session.setBranch(GitBranches.validate(branch == null ? settings.branch() : branch));
        session.setChangedSince(GitChangedFiles.validate(since == null ? settings.changedSince() : since));
    }

    private String optionValue(ApplicationArguments args, String name) {
        List<String> values = args.getOptionValues(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }
}
