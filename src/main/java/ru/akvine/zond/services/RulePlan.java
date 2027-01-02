package ru.akvine.zond.services;

import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractUnusedDeclarationRule;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.support.ApplicationEntrypoints;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.SpringEnvironments;

import java.util.ArrayList;
import java.util.List;

/** Набор правил одного запуска. Отбор и оценка находок используют одни и те же настройки. */
public record RulePlan(List<Rule> active, int disabled, RuleSettings settings, ScanOptions options) {
    public RulePlan {
        active = List.copyOf(active);
    }

    public record Result(FindingFilters.Result findings, List<RuleTiming> timings, long checkNanos) {
    }

    public static RulePlan select(List<Rule> rules, RuleSettings settings, ScanOptions options) {
        List<Rule> active = new ArrayList<>();
        int disabled = 0;
        for (Rule rule : rules) {
            if (!rule.enabled()) {
                continue;
            }
            ErrorLevel level = settings.level(rule.code(), rule.name()).orElseGet(rule::errorLevel);
            if (options.allows(rule.code(), rule.name(), level)) {
                active.add(rule);
            } else {
                disabled++;
            }
        }
        active.sort(RuleCatalog.BY_CODE);
        return new RulePlan(active, disabled, settings, options);
    }

    public Result run(ScanContext project, ScanContext local, RuleExecutor executor, FindingAssessment assessment) {
        return run(project, local, executor, assessment, settings.environments());
    }

    public Result run(ScanContext project, ScanContext local, RuleExecutor executor, FindingAssessment assessment,
                      SpringEnvironments environments) {
        FindingFilters filters = new FindingFilters(options, active);
        // Время анализа не включает загрузку исходников и подготовку отчёта.
        long started = System.nanoTime();
        List<ScanContext> parts = prepareParts(project, environments);
        RuleEvaluator evaluator = new RuleEvaluator(parts, local, active, settings);
        RuleExecutor.Result result = executor.run(active, options.threadCount(), evaluator::evaluate);
        List<Violation> assessed = assessment.apply(filters.assess(result.violations(), parts));
        long checkNanos = System.nanoTime() - started;
        return new Result(filters.select(assessed, project), result.timings(), checkNanos);
    }

    public List<ScanContext> prepareParts(ScanContext project) {
        return prepareParts(project, settings.environments());
    }

    public List<ScanContext> prepareParts(ScanContext project, SpringEnvironments environments) {
        List<ScanContext> parts = ProjectParts.split(project);
        SpringConditions.install(parts, environments);
        if (active.stream().anyMatch(rule -> rule instanceof AbstractUnusedDeclarationRule
                || rule instanceof UnusedCodeRule)) {
            for (ScanContext part : parts) {
                ApplicationEntrypoints.install(part.sources());
            }
        }
        return parts;
    }
}
