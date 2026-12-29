package ru.akvine.zond.services;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.GeneratedSources;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.RuleCodes;

/** Готовит находки для отчёта, сохраняя исходные результаты правил. */
public final class FindingFilters {
    private static final Comparator<Violation> BY_LOCATION =
            Comparator.comparing((Violation issue) -> issue.file().toString()).thenComparingInt(Violation::line);

    private final ScanOptions options;
    private final Set<String> testRules;
    private final boolean checksUnusedClasses;

    public FindingFilters(ScanOptions options, List<Rule> activeRules) {
        this.options = options;
        this.testRules = options.testRulesOnly()
                ? activeRules.stream().filter(Rule::appliesToTests).map(Rule::code).collect(Collectors.toSet())
                : Set.of();
        this.checksUnusedClasses = activeRules.stream()
                .anyMatch(rule -> RuleCodes.UNUSED_CLASS_RULE_CODE.equals(rule.code()));
    }

    public record Result(List<Violation> violations, int suppressedCount, int lowConfidenceCount) {}

    public List<Violation> assess(List<Violation> issues, List<ScanContext> parts) {
        // Несколько модулей видят одну и ту же схему БД или конфигурацию в корне проекта.
        List<Violation> unique = parts.size() > 1 ? issues.stream().distinct().toList() : issues;
        return checksUnusedClasses ? DeadCode.demote(unique, parts) : unique;
    }

    public Result select(List<Violation> issues, ScanContext context) {
        if (issues.isEmpty()) {
            return new Result(List.of(), 0, 0);
        }
        Set<Path> generated = GeneratedSources.of(context.sources());
        Suppressions suppressions = new Suppressions();
        List<Violation> visible = new ArrayList<>();
        int suppressed = 0;
        int lowConfidence = 0;
        for (Violation issue : issues) {
            if (!inScope(issue, context.root(), generated)) {
                continue;
            }
            // Комментарий имеет приоритет. Одну находку учитываем только в одном счётчике.
            if (suppressions.isSuppressed(issue)) {
                suppressed++;
            } else if (!issue.confidenceOrDefault().isAtLeast(options.minConfidence())) {
                lowConfidence++;
            } else {
                visible.add(issue);
            }
        }
        mergeAccesses(visible, RuleCodes.EMPTY_OPTIONAL_ACCESS_RULE_CODE, RuleCodes.OPTIONAL_MISUSE_RULE_CODE);
        mergeAccesses(visible, RuleCodes.ALWAYS_NULL_DEREFERENCE_RULE_CODE, RuleCodes.NULLABLE_DEREFERENCE_RULE_CODE);
        mergeAccesses(visible, RuleCodes.ALWAYS_NULL_DEREFERENCE_RULE_CODE, RuleCodes.NULL_UNBOXING_RULE_CODE);
        mergeAccesses(visible, RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE, RuleCodes.UNCHECKED_SEARCH_INDEX_RULE_CODE);
        mergeAccesses(visible, RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE, RuleCodes.INDEX_WITHOUT_LENGTH_CHECK_RULE_CODE);
        preferAtSameSite(visible, RuleCodes.UNCHECKED_SEARCH_INDEX_RULE_CODE, RuleCodes.BINARY_SEARCH_SENTINEL_RULE_CODE, false);
        preferAtSameSite(visible, RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE, RuleCodes.CHARACTER_TABLE_INDEX_RULE_CODE, false);
        visible.sort(BY_LOCATION);
        return new Result(ReportPrivacy.protect(context, visible), suppressed, lowConfidence);
    }

    // Сначала применяем настройки и подавления. Если точная диагностика выключена,
    // общее предупреждение должно остаться в отчёте.
    private static void mergeAccesses(List<Violation> visible, String confirmed, String possible) {
        preferAtSameSite(visible, confirmed, possible, true);
    }

    private static void preferAtSameSite(List<Violation> visible, String primary, String secondary,
                                         boolean requireFlowProof) {
        Set<FindingAssessment.Site> proven = new HashSet<>();
        for (Violation issue : visible) {
            FindingEvidence evidence = issue.evidence();
            if (primary.equals(issue.ruleCode())
                    && (!requireFlowProof || issue.confidenceOrDefault() == Confidence.CONFIRMED
                    && evidence.kind() == FindingEvidence.Kind.FLOW)
                    && evidence.column() > 0 && evidence.endColumn() > 0) {
                proven.add(FindingAssessment.Site.of(issue));
            }
        }
        if (!proven.isEmpty()) {
            visible.removeIf(issue -> secondary.equals(issue.ruleCode())
                    && proven.contains(FindingAssessment.Site.of(issue)));
        }
    }

    public boolean inScope(Violation issue, Path root, Set<Path> generated) {
        Path file = issue.file();
        if (issue.errorLevel().ordinal() > options.minLevel().ordinal() || !options.isChanged(file)) {
            return false;
        }
        // Копии, сторонний и сгенерированный код нужны для разрешения ссылок.
        if (options.isBuildOutput(root, file) || options.isVendored(root, file) || generated.contains(file)) {
            return false;
        }
        return !options.testRulesOnly() || testRules.contains(issue.ruleCode()) || !options.isTestFile(root, file);
    }
}
