package ru.akvine.zond.services;

import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.SpringEnvironments;
import ru.akvine.zond.rules.support.privacy.PrivateText;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Запуски последовательны. Общие исходники разбираются один раз, каждый граф и индекс принадлежит своему набору профилей. */
public record ProfileScans(RulePlan plan, ScanProgressListener progress, ConfidenceCalibration calibration,
                           int memoryMb, boolean insights, boolean measureMemory) {
    public record Result(RulePlan.Result report, AnalysisRun primary, List<String> summary) {
    }

    public record Position(ScanProgressListener listener, int offset, int executions) implements ScanProgressListener {
        @Override
        public void onRuleStarted(int number, int total, Rule rule) {
            listener.onRuleStarted(offset + number, executions, rule);
        }

        @Override
        public void onRuleFinished(int number, int total, Rule rule, long nanos) {
            listener.onRuleFinished(offset + number, executions, rule, nanos);
        }
    }

    public Result run(ScanContext context, LoadResult loaded, Path cache) {
        SpringEnvironments environments = plan.settings().environments();
        List<List<String>> alternatives = environments.alternatives();
        progress.onScanStarted(plan.active(), plan.options());
        if (alternatives.isEmpty()) {
            return evaluate(context, loaded, cache, environments.active(), progress);
        }
        // Основной профиль проверяется последним. После цикла его индексы и настройки остаются доступны отчёту.
        List<List<String>> scenarios = new ArrayList<>(alternatives);
        scenarios.add(environments.active());
        int count = plan.active().size();
        int total = Math.multiplyExact(count, scenarios.size());
        Combined combined = new Combined();
        for (int i = 0; i < alternatives.size(); i++) {
            ScanContext independent = new ScanContext(context.root(), context.sources(), context.configFiles(),
                    context.textFiles(), context.folderFiles());
            List<String> selected = scenarios.get(i);
            Result variant = evaluate(independent, loaded, cache, selected, new Position(progress, i * count, total));
            combined.add(label(selected), variant);
        }
        Result main = evaluate(context, loaded, cache, environments.active(),
                new Position(progress, alternatives.size() * count, total));
        combined.add(label(environments.active()), main);
        return combined.finish(main.primary(), scenarios.size());
    }

    public Result evaluate(ScanContext context, LoadResult loaded, Path cache, List<String> selected,
                           ScanProgressListener listener) {
        ScanOptions options = plan.options();
        Path directory = cache == null || selected.isEmpty() ? cache
                : cache.resolve("profiles").resolve(MethodStore.hash(String.join(",", selected)));
        MethodStore store = new MethodStore(context.root(), directory, memoryMb);
        AnalysisRun analysis = new AnalysisRun(loaded.sources(), store, memoryMb, insights, ExecutionSources::test);
        analysis.coverage().inputs(loaded, options.missingDependencies());
        analysis.coverage().libraries(options.modules());
        RulePlan.Result result = plan.run(context, context.forLocalRules(options),
                new RuleExecutor(listener, measureMemory),
                new FindingAssessment(analysis.coverage(), calibration), new SpringEnvironments(selected, List.of()));
        store.save();
        return new Result(result, analysis, List.of());
    }

    public static String label(List<String> profiles) {
        return profiles.isEmpty() ? "из настроек проекта" : PrivateText.mask(String.join(",", profiles));
    }

    public static final class Combined {
        private final Map<Violation, List<String>> environments = new LinkedHashMap<>();
        private final Map<String, RuleTiming> timings = new LinkedHashMap<>();
        private final List<String> summary = new ArrayList<>();
        private final List<String> partial = new ArrayList<>();
        private int suppressed;
        private int lowConfidence;
        private long duration;

        public void add(String profiles, Result result) {
            FindingFilters.Result findings = result.report().findings();
            for (Violation finding : findings.violations()) {
                List<String> labels = environments.computeIfAbsent(finding, ignored -> new ArrayList<>());
                if (labels.isEmpty() || !labels.getLast().equals(profiles)) {
                    labels.add(profiles);
                }
            }
            duration += result.report().checkNanos();
            result.report().timings().forEach(time -> timings.merge(time.code(), time, RuleTiming::sum));
            suppressed += findings.suppressedCount();
            lowConfidence += findings.lowConfidenceCount();
            summary.add("Профили Spring · " + profiles + " · находок " + findings.violations().size());
            if (result.primary().partial()) {
                partial.add(profiles);
            }
        }

        public Result finish(AnalysisRun primary, int scenarios) {
            List<Violation> findings = new ArrayList<>(environments.size());
            environments.forEach((finding, profiles) -> findings.add(profiles.size() == scenarios ? finding
                    : finding.withMessage(finding.message() + " Профили Spring · " + String.join(" или ", profiles) + ".")));
            findings.sort(FindingFilters.BY_LOCATION);
            if (!partial.isEmpty()) {
                primary.coverage().partialProfiles(partial);
            }
            FindingFilters.Result filtered = new FindingFilters.Result(List.copyOf(findings), suppressed, lowConfidence);
            return new Result(new RulePlan.Result(filtered, List.copyOf(timings.values()), duration), primary,
                    List.copyOf(summary));
        }
    }
}
