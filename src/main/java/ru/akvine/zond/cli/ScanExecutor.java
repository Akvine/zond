package ru.akvine.zond.cli;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.akvine.zond.loaders.GitBranches;
import ru.akvine.zond.loaders.GitChangedFiles;
import ru.akvine.zond.loaders.GitComparison;
import ru.akvine.zond.loaders.GitSnapshot;
import ru.akvine.zond.loaders.HashChangedFiles;
import ru.akvine.zond.loaders.BootArtifacts;
import ru.akvine.zond.loaders.BuildClasspath;
import ru.akvine.zond.loaders.MavenClasspathResolver;
import ru.akvine.zond.loaders.ScanInputs;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.printers.PrinterFactory;
import ru.akvine.zond.printers.StatisticReportPrinter;
import ru.akvine.zond.rules.files.MigrationBaseline;
import ru.akvine.zond.rules.support.openapi.OpenApiBaseline;
import ru.akvine.zond.rules.support.protobuf.ProtoBaseline;
import ru.akvine.zond.services.Failures;
import ru.akvine.zond.services.Scanner;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Запускает сканирование с настройками сеанса и выводит результат туда, куда они указывают
 */
@Component
@RequiredArgsConstructor
public class ScanExecutor {
    public static final int EXIT_OK = 0;
    public static final int EXIT_VIOLATIONS_FOUND = 1;
    public static final int EXIT_ERROR = 2;
    private static final int SHOWN_MISSING = 5;
    private static final String TOTAL_TIME = "Затраченное время: ";
    private static final DateTimeFormatter CHECK_TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final Scanner scanner;
    private final PrinterFactory printerFactory;
    private final MavenClasspathResolver classpathResolver;
    private final GitChangedFiles gitChanges;
    private final HashChangedFiles hashChanges;

    /**
     * Что считать измененным в этом запуске
     *
     * @param files    измененные файлы; null - проверять весь проект
     * @param snapshot хеши файлов, которые нужно запомнить после проверки; null - изменения дал git
     */
    public record Changed(Set<Path> files, HashChangedFiles.Snapshot snapshot) {
        private static final Changed WHOLE_PROJECT = new Changed(null, null);

        public boolean isNothing() {
            return files != null && files.isEmpty();
        }
    }

    /**
     * @return код завершения: 0 - проблем нет, 1 - проблемы найдены, 2 - сканирование не удалось
     */
    public int scan(Path target, SessionSettings settings) {
        try {
            ScanResult result = run(target, settings, true);
            System.out.println(TOTAL_TIME + settings.getTimeUnit().format(result.checkNanos()));
            return result.hasViolations() ? EXIT_VIOLATIONS_FOUND : EXIT_OK;
        } catch (RuntimeException exception) {
            // У ошибки без текста называем ее вид и место: «Ошибка: null» ничего не объясняет
            String message = exception.getMessage();
            System.err.println("Ошибка: " + (message == null || message.isBlank() ? Failures.describe(exception) : message));
            return EXIT_ERROR;
        }
    }

    /**
     * Сканирует и пишет отчеты так, как задано настройками сеанса.
     *
     * @param reportToConsole выводить ли находки в консоль, когда файл отчета не задан; страница в браузере
     *                        показывает их сама и в консоли не дублирует
     * @return результат сканирования
     */
    public ScanResult run(Path target, SessionSettings settings, boolean reportToConsole) {
        if (!settings.getBranch().isEmpty()) {
            ScanResult result = scanBranch(target, settings);
            return publish(result, settings, reportToConsole, Changed.WHOLE_PROJECT);
        }
        if (settings.isIncludeImpacted() && settings.isChangedOnly() && Files.isDirectory(target)) {
            Optional<GitChangedFiles.Changes> changes = gitChanges.find(target, settings.getChangedSince(), true);
            if (changes.isPresent() && !changes.get().revision().isEmpty()) {
                ScanResult result = scanWorkingImpact(target.toAbsolutePath().normalize(), settings, changes.get());
                return publish(result, settings, reportToConsole, Changed.WHOLE_PROJECT);
            }
        }
        Changed changed = changedFilesOf(target, settings);
        // Изменений нет - проверять нечего: проект даже не читаем, но отчет пишем, чтобы его было видно
        try (BootArtifacts packaged = new BootArtifacts()) {
            ScanResult result = changed.isNothing()
                    ? emptyResult(target, settings)
                    : scanner.scan(target, optionsOf(target, settings, packaged).withChangedFiles(changed.files()));
            return publish(result, settings, reportToConsole, changed);
        }
    }

    public ScanResult scanBranch(Path target, SessionSettings settings) {
        boolean compare = settings.isIncludeImpacted() && Files.isDirectory(target);
        GitComparison selection = GitComparison.between(target, settings.getBranch(), settings.getChangedSince(), compare);
        Path directory = GitBranches.directoryOf(target);
        ScanOptions options = settings.toScanOptions();
        Set<Path> changed = selection.files().stream()
                .filter(name -> compare ? ScanInputs.forSnapshot(name) : ScanInputs.supported(name))
                .filter(name -> options.includes(directory, directory.resolve(name))).collect(Collectors.toSet());
        if (settings.reportFile() != null) {
            System.out.println(selection.description());
        }
        if (changed.isEmpty()) {
            return emptyResult(target, settings, selection.description());
        }
        // Неизменённые исходники из того же коммита нужны для разрешения ссылок и проектных правил.
        boolean singleFile = Files.isRegularFile(target);
        try (GitSnapshot snapshot = GitSnapshot.open(directory, selection.commit(),
                path -> singleFile ? changed.contains(path) : ScanInputs.forSnapshot(path)
                        && options.includes(directory, directory.resolve(path)))) {
            Path root = snapshot.root();
            Set<Path> included = changed.stream().map(root::resolve).filter(Files::isRegularFile)
                    .collect(Collectors.toSet());
            if (compare) {
                GitImpact impact = previous(directory, selection.ancestor(), settings);
                ScanOptions full = optionsOf(root, settings, null);
                ScanOptions modified = full.withChangedFiles(included);
                ScanResult scan = scanner.forComparison(root, full, context -> {
                    MigrationBaseline.attach(context, directory, selection, modified);
                    ProtoBaseline.attach(context, directory, selection, modified);
                    OpenApiBaseline.attach(context, directory, selection, modified);
                });
                Set<Path> affected = changed.stream().map(directory::resolve).collect(Collectors.toSet());
                ScanResult restored = new BranchReport(root, directory).restore(scan, target, selection.description());
                return scanner.publishComparison(impact.select(restored, affected, included.size()));
            }
            if (included.isEmpty()) {
                return emptyResult(target, settings, selection.description());
            }
            Path input = singleFile ? root.resolve(target.getFileName()) : root;
            // Снимок ветки не должен использовать содержимое target из рабочего дерева.
            ScanOptions branchOptions = optionsOf(input, settings, null).withChangedFiles(included);
            ScanResult scan = scanner.scanSnapshot(input, branchOptions, context -> {
                MigrationBaseline.attach(context, directory, selection, branchOptions);
                ProtoBaseline.attach(context, directory, selection, branchOptions);
                OpenApiBaseline.attach(context, directory, selection, branchOptions);
            });
            return new BranchReport(root, directory).restore(scan, target, selection.description());
        }
    }

    public ScanResult scanWorkingImpact(Path directory, SessionSettings settings, GitChangedFiles.Changes range) {
        ScanOptions options = settings.toScanOptions();
        Set<Path> changed = range.files().stream().filter(path -> path.startsWith(directory))
                .filter(path -> ScanInputs.forSnapshot(directory.relativize(path)) && options.includes(directory, path))
                .collect(Collectors.toSet());
        if (changed.isEmpty()) {
            return emptyResult(directory, settings);
        }
        GitImpact impact = previous(directory, range.revision(), settings);
        ScanResult current = scanner.forComparison(directory, optionsOf(directory, settings, null), context -> {});
        int files = Math.toIntExact(changed.stream().filter(Files::isRegularFile).count());
        return scanner.publishComparison(impact.select(current, changed, files));
    }

    public GitImpact previous(Path directory, String revision, SessionSettings settings) {
        ScanOptions options = settings.toScanOptions();
        try (GitSnapshot previous = GitSnapshot.open(directory, revision, path -> ScanInputs.forSnapshot(path)
                && options.includes(directory, directory.resolve(path)))) {
            Path root = previous.root();
            ScanResult scan = scanner.forComparison(root, optionsOf(root, settings, null), context -> {});
            return new GitImpact(new BranchReport(root, directory).restore(scan, directory, ""));
        }
    }

    public ScanResult emptyResult(Path target, SessionSettings settings, String... description) {
        return new ScanResult(target, 0, 0, 0, List.of(), 0, settings.isSkipTests(), List.of(), 0, List.of(), 0, 0,
                ScanInsights.EMPTY.withSummary(List.of(description)));
    }

    public ScanResult publish(ScanResult result, SessionSettings settings, boolean reportToConsole, Changed changed) {
        if (settings.reportFile() != null || reportToConsole) {
            printerFactory.create(settings.reportFile()).print(result);
        }
        // Точка отсчета сдвигается, только когда отчет уже записан: иначе находки этого запуска пропали бы
        remember(changed);
        // Время считается от запуска первого правила: загрузка и разбор кода в него не входят
        if (settings.getStatisticReportFile() != null) {
            new StatisticReportPrinter(
                    settings.getStatisticReportFile(), settings.getTimeUnit(), settings.getTimingThresholds())
                    .print(result);
        }
        return result;
    }

    /**
     * Измененные файлы, если просили проверять только их. В репозитории git их называет git, в остальных
     * папках они находятся сравнением хешей с теми, что запомнены после прошлой проверки
     */
    private Changed changedFilesOf(Path target, SessionSettings settings) {
        if (!settings.isChangedOnly()) {
            return Changed.WHOLE_PROJECT;
        }
        Optional<GitChangedFiles.Changes> byGit = gitChanges.find(target, settings.getChangedSince());
        if (byGit.isPresent()) {
            System.out.println("Измененных файлов: " + byGit.get().files().size()
                    + " (сравнение с " + byGit.get().base() + ")");
            return new Changed(byGit.get().files(), null);
        }

        ScanOptions options = settings.toScanOptions();
        HashChangedFiles.Changes byHash = hashChanges.find(target, file -> options.includes(target, file));
        if (!settings.getChangedSince().isEmpty()) {
            System.out.println("Точка отсчета '" + settings.getChangedSince() + "' не используется: она имеет смысл"
                    + " только в репозитории git");
        }
        if (byHash.previous() == null) {
            System.out.println("Папка не лежит в репозитории git либо git не установлен: измененные файлы ищутся"
                    + " по хешам. Прошлой проверки еще не было, поэтому проверяются все файлы");
            return new Changed(null, byHash.current());
        }
        System.out.println("Измененных файлов: " + byHash.files().size()
                + " (сравнение по хешам файлов с проверкой от " + CHECK_TIME.format(byHash.previous()) + ")");
        return new Changed(byHash.files(), byHash.current());
    }

    // Не запомнили хеши - следующая проверка просто пройдет по тем же файлам еще раз: это не повод считать
    // неудачной нынешнюю
    private void remember(Changed changed) {
        if (changed.snapshot() == null) {
            return;
        }
        try {
            Path file = hashChanges.remember(changed.snapshot());
            if (changed.files() == null) {
                System.out.println("Хеши файлов сохранены в " + file + ": следующая проверка покажет находки"
                        + " только в том, что с этого момента изменится");
            }
        } catch (UncheckedIOException exception) {
            System.err.println(exception.getMessage() + ": " + exception.getCause().getMessage());
        }
    }

    // К библиотекам из настроек добавляются найденные по pom.xml проекта: с ними правила узнают типы
    // из Spring, JPA и других зависимостей, а не судят о них по именам
    private ScanOptions optionsOf(Path target, SessionSettings settings, BootArtifacts packaged) {
        ScanOptions options = settings.toScanOptions();
        if (settings.getClasspathFile() != null) {
            BuildClasspath.Export exported = BuildClasspath.read(target, settings.getClasspathFile());
            System.out.println("Импорт classpath сборки из " + settings.getClasspathFile()
                    + ". Доступно путей " + exported.entries() + ", отсутствует " + exported.missing().size());
            return options.withModules(exported.modules()).withMissingDependencies(exported.missing());
        }
        if (!settings.isAutoClasspath()) {
            return options;
        }
        MavenClasspathResolver.Resolved resolved = classpathResolver.resolve(target, packaged);
        if (resolved.modules().modules().isEmpty()) {
            return options;
        }
        System.out.println("Библиотеки проекта: найдено " + resolved.jars().size() + ". Репозитории: " + resolved.repository()
                + resolved.gradleCache().map(cache -> " и " + cache).orElse("")
                + (packaged != null && packaged.resolvedCount() > 0
                        ? ", в том числе из локальных сборок Spring Boot: " + packaged.resolvedCount() : "")
                + (resolved.missing().isEmpty() ? "" : "; не найдено " + resolved.missing().size() + ": "
                + String.join(", ", resolved.missing().subList(0, Math.min(SHOWN_MISSING, resolved.missing().size())))
                + (resolved.missing().size() > SHOWN_MISSING ? " и другие" : "")));
        return options.withModules(resolved.modules()).withMissingDependencies(resolved.missing());
    }
}
