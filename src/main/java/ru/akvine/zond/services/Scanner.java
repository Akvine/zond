package ru.akvine.zond.services;

import java.nio.file.Path;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.ConfigLoader;
import ru.akvine.zond.loaders.ParserSession;
import ru.akvine.zond.loaders.SourceLoader;
import ru.akvine.zond.loaders.TextFileLoader;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.AbstractUnusedDeclarationRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.support.ApplicationEntrypoints;
import ru.akvine.zond.rules.support.SpringConditions;

@Service
@RequiredArgsConstructor
public class Scanner {
    private final SourceLoader sourceLoader;
    private final ConfigLoader configLoader;
    private final TextFileLoader textFileLoader;
    private final List<Rule> rules;
    private final ScanProgressListener progressListener;
    private final RuleSettings ruleSettings;

    @Value("${zond.scan.incremental:true}")
    private boolean incremental = true;

    @Value("${zond.scan.cache-dir:}")
    private String cacheDir = "";

    @Value("${zond.scan.memory-mb:0}")
    private int memoryMb;

    @Value("${zond.scan.target-java:0}")
    private int targetJava;

    @Value("${zond.report.insights:false}")
    private boolean insights;

    @Value("${zond.report.baseline:}")
    private String baseline = "";

    @Value("${zond.report.save-baseline:}")
    private String saveBaseline = "";

    @Value("${zond.analysis.labels:}")
    private String labels = "";

    @Value("${zond.report.quality:}")
    private String quality = "";

    public ScanResult scan(Path root) {
        return scan(root, ScanOptions.defaults());
    }

    public ScanResult scan(Path root, ScanOptions options) {
        Path cache = incremental && !cacheDir.isBlank() ? Path.of(cacheDir) : null;
        return scanWithCache(root, options, cache);
    }

    public ScanResult scanSnapshot(Path root, ScanOptions options) {
        // Временный каталог уникален для запуска. Файл кеша с таким ключом никогда не будет прочитан.
        return scanWithCache(root, options, null);
    }

    public ScanResult scanWithCache(Path root, ScanOptions options, Path cache) {
        return ParserSession.run(() -> {
            ConfidenceCalibration calibration = ConfidenceCalibration.load(labels);
            LoadResult loaded = sourceLoader.load(
                    root, file -> options.includes(root, file), options.classpath(), options.threadCount());
            ScanContext context = loadContext(root, loaded, options);
            ScanContext local = context.forLocalRules(options);
            MethodStore store = new MethodStore(root, cache, memoryMb);
            AnalysisRun analysis = new AnalysisRun(loaded.sources(), store, memoryMb, insights);
            analysis.coverage().inputs(loaded, options.missingDependencies());

            List<Rule> enabled = rules.stream().filter(Rule::enabled).toList();
            List<Rule> active = enabled.stream()
                    .filter(rule -> options.allows(rule.code(), rule.name(), levelOf(rule)))
                    .sorted(RuleCatalog.BY_CODE)
                    .toList();
            FindingFilters filters = new FindingFilters(options, active);
            progressListener.onScanStarted(active, options);

            // Время анализа не включает загрузку исходников и подготовку отчёта.
            long started = System.nanoTime();
            List<ScanContext> parts = ProjectParts.split(context);
            SpringConditions.install(parts);
            if (active.stream().anyMatch(rule -> rule instanceof AbstractUnusedDeclarationRule || rule instanceof UnusedCodeRule)) {
                parts.forEach(part -> ApplicationEntrypoints.install(part.sources()));
            }
            RuleEvaluator evaluator = new RuleEvaluator(parts, local, active, ruleSettings);
            RuleExecutor.Result result = new RuleExecutor(progressListener, !quality.isBlank())
                    .run(active, options.threadCount(), evaluator::evaluate);
            List<Violation> assessed = new FindingAssessment(analysis.coverage(), calibration)
                    .apply(filters.assess(result.violations(), parts));
            long checkNanos = System.nanoTime() - started;

            FindingFilters.Result report = filters.select(assessed, context);
            store.save();
            ScanInsights details = FindingsReview.build(
                    context,
                    report.violations(),
                    analysis,
                    insights,
                    baseline,
                    saveBaseline,
                    active,
                    options,
                    loaded.failedFiles().isEmpty() && !analysis.partial(),
                    ruleSettings.analysisKey() + "|" + targetJava + calibration.signature());
            if (insights && !calibration.metrics().isEmpty()) {
                details = details.withSummary(calibration.summary());
            }
            int files = loaded.sources().size() + loaded.copies().size()
                    + context.configFiles().size() + context.textFiles().size();
            ScanResult scan = new ScanResult(
                    root,
                    files,
                    active.size(),
                    enabled.size() - active.size(),
                    report.violations(),
                    report.suppressedCount(),
                    options.skipTests(),
                    loaded.failedFiles(),
                    report.lowConfidenceCount(),
                    result.timings(),
                    checkNanos,
                    options.changedOnly() ? changedCount(options, loaded, context.configFiles(), context.textFiles()) : null,
                    details);
            if (!quality.isBlank()) {
                RuleQualityReport.write(Path.of(quality), scan, calibration.metrics());
            }
            return scan;
        });
    }

    public ScanContext loadContext(Path root, LoadResult loaded, ScanOptions options) {
        List<ConfigFile> configFiles = options.scans(FileKind.CONFIG)
                ? configLoader.load(root, file -> options.includes(root, file), ConfigNames.of(loaded.sources()))
                : List.of();
        List<TextFile> textFiles = textFileLoader.load(root, file -> options.includes(root, file)).stream()
                .filter(file -> options.scans(file.type().getKind()))
                .toList();
        return new ScanContext(root, loaded.sources(), configFiles, textFiles);
    }

    // Сколько из прочитанных файлов изменено: по ним и показаны находки
    private int changedCount(
            ScanOptions options, LoadResult loaded, List<ConfigFile> configFiles, List<TextFile> textFiles) {
        long sources = loaded.sources().stream()
                        .filter(source -> options.isChanged(source.path()))
                        .count()
                + loaded.copies().stream().filter(options::isChanged).count();
        long configs = configFiles.stream()
                .filter(file -> options.isChanged(file.path()))
                .count();
        long texts = textFiles.stream()
                .filter(file -> options.isChanged(file.path()))
                .count();
        return (int) (sources + configs + texts);
    }

    private ErrorLevel levelOf(Rule rule) {
        return ruleSettings.level(rule.code(), rule.name()).orElseGet(rule::errorLevel);
    }
}
