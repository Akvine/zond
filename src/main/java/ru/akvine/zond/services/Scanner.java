package ru.akvine.zond.services;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import org.springframework.stereotype.Service;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.ConfigLoader;
import ru.akvine.zond.loaders.SourceLoader;
import ru.akvine.zond.loaders.IncrementalJava;
import ru.akvine.zond.loaders.TextFileLoader;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.GeneratedSources;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.ConfigRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.SyntaxRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class Scanner {
    private final SourceLoader sourceLoader;
    private final ConfigLoader configLoader;
    private final TextFileLoader textFileLoader;
    private final List<Rule> rules;
    private final ScanProgressListener progressListener;
    private final RuleSettings ruleSettings;

    @Value("${zond.scan.incremental:true}") private boolean incremental = true;
    @Value("${zond.scan.cache-dir:}") private String cacheDir = "";
    @Value("${zond.scan.memory-mb:0}") private int memoryMb;
    @Value("${zond.scan.target-java:0}") private int targetJava;
    @Value("${zond.report.insights:false}") private boolean insights;
    @Value("${zond.report.baseline:}") private String baseline = "";
    @Value("${zond.report.save-baseline:}") private String saveBaseline = "";

    public ScanResult scan(Path root) {
        return scan(root, ScanOptions.defaults());
    }

    public ScanResult scan(Path root, ScanOptions options) {
        // Файлы, исключенные настройками, отсеиваются до разбора
        LoadResult loaded = sourceLoader.load(
                root, file -> options.includes(root, file), options.classpath(), options.threadCount());
        // Виды файлов, отключенные настройками zond.scan.*, в проверку не попадают
        List<ConfigFile> configFiles = options.scans(FileKind.CONFIG)
                ? configLoader.load(root, file -> options.includes(root, file), ConfigNames.of(loaded.sources()))
                : List.of();
        List<TextFile> textFiles = textFileLoader.load(root, file -> options.includes(root, file)).stream()
                .filter(file -> options.scans(file.type().getKind()))
                .toList();
        ScanContext context = new ScanContext(root, loaded.sources(), configFiles, textFiles);
        MethodStore store = new MethodStore(root, !incremental || cacheDir.isBlank() ? null : Path.of(cacheDir), memoryMb);
        AnalysisRun analysis = new AnalysisRun(loaded.sources(), store, memoryMb);
        // Правила, которым нужен проект целиком (граф вызовов, поиск неиспользуемого, сверка со схемой БД),
        // получают его весь и при проверке только измененных файлов: иначе выводы были бы неверными. Правила,
        // которые смотрят файл сам по себе, запускаются только на измененных
        ScanContext perFile = options.changedOnly()
                ? new ScanContext(
                        root,
                        loaded.sources().stream().filter(source -> options.isChanged(source.path())).toList(),
                        configFiles.stream().filter(file -> options.isChanged(file.path())).toList(),
                        textFiles)
                : context;

        // Правила идут по номеру кода, чтобы прогресс шел предсказуемо
        List<Rule> enabledRules = rules.stream().filter(Rule::enabled).toList();
        List<Rule> activeRules = enabledRules.stream()
                .filter(rule -> options.allows(rule.code(), rule.name(), levelOf(rule)))
                .sorted(RuleCatalog.BY_CODE)
                .toList();

        progressListener.onScanStarted(activeRules, options);
        List<Violation> violations = new ArrayList<>();
        Map<Rule, Long> spent = new ConcurrentHashMap<>();
        // Отсчет времени проверки начинается здесь: код к этому моменту уже загружен и разобран
        long checkStartedAt = System.nanoTime();
        // Независимые проекты внутри каталога проверяются порознь: правила, которым нужен проект целиком,
        // не должны сверять классы, адреса и таблицы одного проекта с другим
        List<ScanContext> parts = ProjectParts.split(context);
        SpringConditions.install(parts);
        for (List<Violation> found : run(activeRules, parts, perFile, options.threadCount(), spent)) {
            violations.addAll(found);
        }
        // Общие файлы (схема базы, docker-compose.yml в корне) видны нескольким частям сразу: находка в таком
        // файле приходит от каждой из них, а в отчете она должна быть одна
        if (parts.size() > 1) {
            List<Violation> distinct = violations.stream().distinct().toList();
            violations.clear();
            violations.addAll(distinct);
        }

        // Ошибка поведения в классе, который не используется, проявиться не может: о классе скажет jr:206
        if (activeRules.stream().anyMatch(rule -> RuleCodes.UNUSED_CLASS_RULE_CODE.equals(rule.code()))) {
            List<Violation> judged = DeadCode.demote(violations, parts);
            violations.clear();
            violations.addAll(judged);
        }

        long checkNanos = System.nanoTime() - checkStartedAt;

        // Правило проходит по уровню, а отдельная его находка может оказаться мягче: она отсеивается так же
        violations.removeIf(violation -> violation.errorLevel().ordinal() > options.minLevel().ordinal());

        // Просили только измененные файлы: находки в остальных не показываются
        if (options.changedOnly()) {
            violations.removeIf(violation -> !options.isChanged(violation.file()));
        }

        // Копии исходников и сгенерированный код в каталогах сборки читаются - по ним видно, что класс или
        // метод используется, - но находки в них не показываются: править там нечего, а копия дала бы
        // каждую находку дважды
        violations.removeIf(violation -> options.isBuildOutput(root, violation.file()));
        // Чужой код, вложенный в проект (third_party, vendor), читается так же, но править его здесь не будут
        violations.removeIf(violation -> options.isVendored(root, violation.file()));
        // Сгенерированный код (@Generated, "Auto-generated ... DO NOT MODIFY") правят через генератор, а не здесь
        Set<Path> generated = GeneratedSources.of(loaded.sources());
        violations.removeIf(violation -> generated.contains(violation.file()));

        // В тестовом коде остаются находки только тех правил, которые тесты и проверяют
        if (options.testRulesOnly()) {
            Set<String> forTests = activeRules.stream().filter(Rule::appliesToTests).map(Rule::code).collect(Collectors.toSet());
            violations.removeIf(violation -> !forTests.contains(violation.ruleCode()) && options.isTestFile(root, violation.file()));
        }

        // Находки, которые в самом коде помечены комментарием zond:ignore
        Suppressions suppressions = new Suppressions();
        int found = violations.size();
        violations.removeIf(suppressions::isSuppressed);

        // Находки, в которых анализатор уверен меньше заданного порога
        int beforeConfidence = violations.size();
        violations.removeIf(violation -> !violation.confidenceOrDefault().isAtLeast(options.minConfidence()));
        int lowConfidence = beforeConfidence - violations.size();

        // Проверка идет по правилам, а читать отчет удобнее по файлам
        violations.sort(Comparator.comparing((Violation violation) -> violation.file().toString())
                .thenComparingInt(Violation::line));
        store.save();
        return new ScanResult(
                root,
                loaded.sources().size() + loaded.copies().size() + configFiles.size() + textFiles.size(),
                activeRules.size(),
                enabledRules.size() - activeRules.size(),
                violations,
                found - beforeConfidence,
                options.skipTests(),
                loaded.failedFiles(),
                lowConfidence,
                activeRules.stream()
                        .map(rule -> new RuleTiming(rule.code(), rule.name(), spent.getOrDefault(rule, 0L)))
                        .toList(),
                checkNanos,
                options.changedOnly() ? changedCount(options, loaded, configFiles, textFiles) : null,
                FindingsReview.build(context, violations, analysis, insights, baseline, saveBaseline,
                        activeRules, options, loaded.failedFiles().isEmpty() && !analysis.partial(),
                        ruleSettings.analysisKey() + "|" + targetJava));
    }

    // Сколько из прочитанных файлов изменено: по ним и показаны находки
    private int changedCount(ScanOptions options, LoadResult loaded, List<ConfigFile> configFiles, List<TextFile> textFiles) {
        long sources = loaded.sources().stream().filter(source -> options.isChanged(source.path())).count()
                + loaded.copies().stream().filter(options::isChanged).count();
        long configs = configFiles.stream().filter(file -> options.isChanged(file.path())).count();
        long texts = textFiles.stream().filter(file -> options.isChanged(file.path())).count();
        return (int) (sources + configs + texts);
    }

    /**
     * @return находки каждого правила в порядке самих правил: от числа потоков итог не зависит
     */
    private List<List<Violation>> run(
            List<Rule> activeRules, List<ScanContext> parts, ScanContext perFile, int threads, Map<Rule, Long> spent) {
        AtomicInteger started = new AtomicInteger();
        var requested = AbstractFlowRule.requestedBy(activeRules);
        if (threads <= 1) {
            return activeRules.stream()
                    .map(rule -> run(rule, parts, perFile, started, activeRules.size(), spent, requested))
                    .toList();
        }

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Violation>>> futures = new ArrayList<>();
            for (Rule rule : activeRules) {
                futures.add(executor.submit(() -> run(rule, parts, perFile, started, activeRules.size(), spent, requested)));
            }
            List<List<Violation>> results = new ArrayList<>();
            for (Future<List<Violation>> future : futures) {
                results.add(await(future));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private List<Violation> run(
            Rule rule, List<ScanContext> parts, ScanContext perFile, AtomicInteger started, int total,
            Map<Rule, Long> spent, Set<FlowAnalysis.Kind> requested) {
        int number = started.incrementAndGet();
        progressListener.onRuleStarted(number, total, rule);
        // Время считается в том же потоке, где работает правило: ожидание в очереди в него не входит
        long startedAt = System.nanoTime();
        try {
            return withLevel(
                    ruleSettings.level(rule.code(), rule.name()), rule.confidence(), apply(rule, parts, perFile, requested));
        } catch (RuntimeException | StackOverflowError failure) {
            // По самой ошибке не видно, какое правило работало, а текста у нее может не быть вовсе
            throw new RuleFailedException(rule, failure);
        } finally {
            long nanos = System.nanoTime() - startedAt;
            spent.put(rule, nanos);
            progressListener.onRuleFinished(number, total, rule, nanos);
        }
    }

    // Ошибку правила отдаем наружу такой же, какой она была бы при работе в один поток
    private List<Violation> await(Future<List<Violation>> future) {
        try {
            return future.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Сканирование прервано", exception);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Правило завершилось с ошибкой", exception.getCause());
        }
    }

    // Уровень правила можно переопределить в настройках: zond.rule.jr-36.level=INFO
    private ErrorLevel levelOf(Rule rule) {
        return ruleSettings.level(rule.code(), rule.name()).orElseGet(rule::errorLevel);
    }

    // Уровень из настроек заменяет уровень всех находок правила. Без настройки остается тот, что дало правило:
    // отдельная находка бывает мягче остальных (цикл бинов при allow-circular-references). Находка, для которой
    // правило не уточнило уверенность, получает уверенность самого правила
    private List<Violation> withLevel(Optional<ErrorLevel> configured, Confidence confidence, List<Violation> violations) {
        return violations.stream()
                .map(violation -> configured.filter(level -> level != violation.errorLevel())
                        .map(violation::withLevel)
                        .orElse(violation))
                .map(violation -> violation.confidence() == null ? violation.withConfidence(confidence) : violation)
                .toList();
    }

    // Правило проверяет либо все загруженное сразу, либо файлы настроек, либо проект целиком,
    // либо каждый Java-файл по отдельности
    private List<Violation> apply(Rule rule, List<ScanContext> parts, ScanContext perFile,
                                  Set<FlowAnalysis.Kind> requested) {
        if (rule instanceof AbstractFlowRule flowRule) {
            return parts.stream().flatMap(part -> flowRule.checkProject(part.sources(), requested).stream()).toList();
        }
        if (rule instanceof ContextRule contextRule) {
            List<Violation> found = parts.stream().flatMap(part -> contextRule.checkContext(part).stream()).toList();
            return contextRule.judgesByAbsenceInCode() && parts.size() > 1
                    ? ProjectParts.confirmedByEveryPart(found, parts)
                    : found;
        }
        if (rule instanceof ConfigRule configRule) {
            return perFile.configFiles().stream().flatMap(file -> configRule.checkConfig(file).stream()).toList();
        }
        if (rule instanceof ProjectRule projectRule) {
            return parts.stream().flatMap(part -> projectRule.checkProject(part.sources()).stream()).toList();
        }
        return perFile.sources().stream().flatMap(source -> (rule instanceof SyntaxRule syntax
                ? IncrementalJava.check(syntax, source) : rule.check(source)).stream()).toList();
    }
}
