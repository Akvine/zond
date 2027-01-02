package ru.akvine.zond.cli;

import lombok.Getter;
import lombok.Setter;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.DurationUnit;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.enums.ReportFormat;
import ru.akvine.zond.models.PathExclusions;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.TimingThresholds;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Настройки текущего запуска: читаются из app.properties и аргументов, меняются из меню
 */
@Getter
@Setter
public class SessionSettings {
    // Больше потоков, чем ядер, проверку не ускоряет; предел защищает от опечатки вроде 1000000
    public static final int MAX_THREADS = 128;

    private static final String DEFAULT_REPORT_NAME = "zond-report";
    private static final String RULES_SEPARATOR = "[,;\\s]+";
    private static final String RULES_DELIMITER = ", ";

    /**
     * Куда писать отчет; null - текущая папка
     */
    private Path reportDirectory;

    /**
     * Имя файла отчета вместе с расширением; null - отчет выводится в консоль
     */
    private String reportFileName;

    private boolean skipTests;
    private ErrorLevel minLevel = ErrorLevel.INFO;

    /**
     * Наименьшая уверенность находки, с которой она попадает в отчет
     */
    private Confidence minConfidence = Confidence.SUSPICION;

    /**
     * В чем показывать время работы правил и всей проверки
     */
    private DurationUnit timeUnit = DurationUnit.MILLISECONDS;

    /**
     * Файл статистики по правилам; null - отчет не нужен
     */
    private Path statisticReportFile;

    /**
     * Пороги цветов времени в статистике по правилам
     */
    private TimingThresholds timingThresholds = TimingThresholds.defaults();

    /**
     * Показывать находки только в измененных файлах: по данным git, а без него - по хешам файлов
     */
    private boolean changedOnly;
    private boolean includeImpacted;

    /**
     * Ветка, в которой проверяются только зафиксированные изменения. Пустая строка оставляет рабочую копию.
     */
    private String branch = "";

    /**
     * База сравнения. Если не задана, для рабочей копии используется HEAD, а для ветки база выбирается автоматически.
     */
    private String changedSince = "";

    /**
     * В тестовом коде работают только правила для тестов, остальные проверяют код приложения
     */
    private boolean testRulesOnly = true;

    /**
     * Коды и имена отключенных правил в том виде, как их задал пользователь
     */
    private final Set<String> disabledRules = new LinkedHashSet<>();

    /**
     * Правила через запятую, кроме которых ничего запускать не нужно; пустая строка - все правила
     */
    private String onlyRules = "";

    /**
     * Библиотеки проверяемого проекта, по которым разрешаются типы
     */
    private List<Path> classpath = List.of();
    private Path classpathFile;

    /**
     * Искать библиотеки проекта самому: по его pom.xml в локальном репозитории Maven
     */
    private boolean autoClasspath = true;

    /**
     * Пути, которые не нужно сканировать
     */
    private PathExclusions exclusions = PathExclusions.none();

    /**
     * Сколько потоков использовать при сканировании: 1 - один, 0 - по числу ядер процессора
     */
    private int threads = 1;

    /**
     * Виды файлов помимо Java, которые проверять не нужно
     */
    private final Set<FileKind> skippedKinds = EnumSet.noneOf(FileKind.class);

    public void setBranch(String branch) {
        this.branch = branch == null ? "" : branch.trim();
        if (!this.branch.isEmpty()) {
            changedOnly = true;
        }
    }

    public void setChangedOnly(boolean changedOnly) {
        this.changedOnly = changedOnly;
        if (!changedOnly) {
            branch = "";
        }
    }

    /**
     * @param reportFile    файл отчета либо null для вывода в консоль
     * @param disabledRules правила через запятую
     * @param minLevel      имя уровня либо пустая строка
     * @throws IllegalArgumentException если уровень задан неверно
     */
    public static SessionSettings of(Path reportFile, String disabledRules, String minLevel, boolean skipTests) {
        SessionSettings settings = new SessionSettings();
        if (reportFile != null) {
            settings.reportDirectory = reportFile.getParent();
            settings.reportFileName = reportFile.getFileName().toString();
        }
        Arrays.stream(disabledRules.split(RULES_SEPARATOR))
                .filter(rule -> !rule.isBlank())
                .forEach(settings.disabledRules::add);
        settings.minLevel = ScanOptions.parse("", minLevel).minLevel();
        settings.skipTests = skipTests;
        return settings;
    }

    /**
     * @return файл отчета либо null, если отчет выводится в консоль
     */
    public Path reportFile() {
        if (reportFileName == null) {
            return null;
        }
        return reportDirectory == null ? Path.of(reportFileName) : reportDirectory.resolve(reportFileName);
    }

    // Формат определяется расширением файла, как и при записи отчета
    public ReportFormat reportFormat() {
        if (reportFileName == null) {
            return ReportFormat.CONSOLE;
        }
        return ReportFormat.of(reportFileName);
    }

    // Имя файла сохраняется, меняется только расширение
    public void setReportFormat(ReportFormat format) {
        if (format == ReportFormat.CONSOLE) {
            reportFileName = null;
            return;
        }
        String current = reportFileName == null ? DEFAULT_REPORT_NAME : reportFileName;
        int dot = current.lastIndexOf('.');
        reportFileName = (dot > 0 ? current.substring(0, dot) : current) + format.getExtension();
    }

    public boolean isScanned(FileKind kind) {
        return !skippedKinds.contains(kind);
    }

    public void setScanned(FileKind kind, boolean scanned) {
        if (scanned) {
            skippedKinds.remove(kind);
        } else {
            skippedKinds.add(kind);
        }
    }

    public String disabledRulesAsText() {
        return String.join(RULES_DELIMITER, disabledRules);
    }

    /**
     * @param value число потоков как его ввели; пустая строка - один поток
     * @return число потоков: 0 - по числу ядер процессора
     * @throws IllegalArgumentException если это не целое число от 0 до {@link #MAX_THREADS}
     */
    public static int parseThreads(String value) {
        if (value == null || value.isBlank()) {
            return 1;
        }
        try {
            int threads = Integer.parseInt(value.trim());
            if (threads >= 0 && threads <= MAX_THREADS) {
                return threads;
            }
        } catch (NumberFormatException exception) {
            // Сообщение ниже общее для "не число" и "число вне диапазона"
        }
        throw new IllegalArgumentException("Число потоков должно быть целым числом от 0 до " + MAX_THREADS
                + " (0 - по числу ядер процессора), а задано '" + value.trim() + "'");
    }

    public ScanOptions toScanOptions() {
        return ScanOptions.parse(disabledRulesAsText(), minLevel.name())
                .withSkipTests(skipTests)
                .withClasspath(classpath)
                .withExclusions(exclusions)
                .withThreads(threads)
                .withMinConfidence(minConfidence)
                .withTimeUnit(timeUnit)
                .withTestRulesOnly(testRulesOnly)
                .withSkippedKinds(skippedKinds)
                .withOnlyRules(onlyRules);
    }
}
