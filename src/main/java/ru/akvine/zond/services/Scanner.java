package ru.akvine.zond.services;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.ConfigLoader;
import ru.akvine.zond.loaders.ParserSession;
import ru.akvine.zond.loaders.ProjectJavaInputs;
import ru.akvine.zond.loaders.SourceLoader;
import ru.akvine.zond.loaders.TextFileLoader;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.SensitiveResourceRule;
import ru.akvine.zond.rules.support.ExecutionSources;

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

    @Value("${zond.scan.include-build-sources:false}")
    private boolean includeBuildSources;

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
        return scanSnapshot(root, options, context -> {});
    }

    public ScanResult scanSnapshot(Path root, ScanOptions options, Consumer<ScanContext> prepare) {
        // Временный каталог уникален для запуска. Файл кеша с таким ключом никогда не будет прочитан.
        return scanWithCache(root, options, null, prepare);
    }

    public ScanResult scanWithCache(Path root, ScanOptions options, Path cache) {
        return scanWithCache(root, options, cache, context -> {});
    }

    public ScanResult scanWithCache(Path root, ScanOptions options, Path cache, Consumer<ScanContext> prepare) {
        return scanWithCache(root, options, cache, prepare, false);
    }

    /** Проверка для сравнения Git не перезаписывает пользовательский baseline или отчёт предыдущей проверкой. */
    public ScanResult forComparison(Path root, ScanOptions options, Consumer<ScanContext> prepare) {
        return scanWithCache(root, options, null, prepare, true);
    }

    public ScanResult scanWithCache(Path root, ScanOptions options, Path cache, Consumer<ScanContext> prepare,
                                    boolean comparison) {
        return ParserSession.run(() -> {
            ConfidenceCalibration calibration = ConfidenceCalibration.load(labels);
            LoadResult loaded = sourceLoader.load(
                    root, new ProjectJavaInputs(root, options, includeBuildSources),
                    options.classpath(), options.threadCount(), options.modules());
            ExecutionSources.register(root, loaded.sources(), options);
            RulePlan plan = RulePlan.select(rules, ruleSettings, options);
            ScanContext context = loadContext(root, loaded, options, plan);
            prepare.accept(context);
            ProfileScans.Result profiles = new ProfileScans(plan, progressListener, calibration, memoryMb, insights,
                    !quality.isBlank()).run(context, loaded, cache);
            AnalysisRun analysis = profiles.primary();
            RulePlan.Result result = profiles.report();

            FindingFilters.Result report = result.findings();
            ScanInsights details = FindingsReview.build(
                    context,
                    report.violations(),
                    analysis,
                    insights,
                    comparison ? "" : baseline,
                    comparison ? "" : saveBaseline,
                    plan.active(),
                    options,
                    loaded.failedFiles().isEmpty() && !analysis.partial(),
                    ruleSettings.analysisKey() + "|" + targetJava + calibration.signature());
            if (insights && !profiles.summary().isEmpty()) {
                details = details.withSummary(profiles.summary());
            }
            if (insights && !calibration.metrics().isEmpty()) {
                details = details.withSummary(calibration.summary());
            }
            int files = loaded.sources().size() + loaded.copies().size()
                    + context.configFiles().size() + context.textFiles().size();
            ScanResult scan = new ScanResult(
                    root,
                    files,
                    plan.active().size(),
                    plan.disabled(),
                    report.violations(),
                    report.suppressedCount(),
                    options.skipTests(),
                    loaded.failedFiles(),
                    report.lowConfidenceCount(),
                    result.timings(),
                    result.checkNanos(),
                    changedCount(options, loaded, context.forLocalRules(options)),
                    details);
            if (!comparison && !quality.isBlank()) {
                RuleQualityReport.write(Path.of(quality), scan, calibration.metrics());
            }
            return scan;
        });
    }

    public ScanResult publishComparison(ScanResult scan) {
        if (!quality.isBlank()) {
            RuleQualityReport.write(Path.of(quality), scan, ConfidenceCalibration.load(labels).metrics());
        }
        return scan;
    }

    public ScanContext loadContext(Path root, LoadResult loaded, ScanOptions options) {
        return loadContext(root, loaded, options, RulePlan.select(rules, ruleSettings, options));
    }

    public ScanContext loadContext(Path root, LoadResult loaded, ScanOptions options, RulePlan plan) {
        List<ConfigFile> configFiles = options.scans(FileKind.CONFIG)
                ? configLoader.load(root, file -> options.includes(root, file), ConfigNames.of(loaded.sources()))
                : List.of();
        boolean extra = options.scans(FileKind.SENSITIVE_FILES)
                && plan.active().stream().anyMatch(SensitiveResourceRule.class::isInstance);
        java.util.Set<Path> configs = configFiles.stream().map(ConfigFile::path).collect(java.util.stream.Collectors.toSet());
        List<TextFile> textFiles = textFileLoader.load(root, file -> options.includes(root, file),
                        kind -> kind == FileKind.SENSITIVE_FILES ? extra : options.scans(kind))
                .stream().filter(file -> file.type().getKind() != FileKind.SENSITIVE_FILES || !configs.contains(file.path()))
                .toList();
        return new ScanContext(root, loaded.sources(), configFiles, textFiles);
    }

    // Списки локальных исходников и конфигураций уже отфильтрованы для правил.
    public Integer changedCount(ScanOptions options, LoadResult loaded, ScanContext local) {
        if (!options.changedOnly()) {
            return null;
        }
        long copies = loaded.copies().stream().filter(options::isChanged).count();
        long texts = local.textFiles().stream().filter(file -> options.isChanged(file.path())).count();
        return Math.toIntExact(local.sources().size() + (long) local.configFiles().size() + texts + copies);
    }
}
