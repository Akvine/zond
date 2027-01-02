package ru.akvine.zond.services;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
    public static final Comparator<Violation> BY_LOCATION =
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
        mergeOptionalCalls(visible);
        preferSpecializedRules(visible);
        mergeQueryWork(visible);
        OperationFindings.mergeWrites(visible);
        IndexFindings.merge(visible);
        mergeAccesses(visible, RuleCodes.ALWAYS_NULL_DEREFERENCE_RULE_CODE, RuleCodes.NULLABLE_DEREFERENCE_RULE_CODE);
        mergeAccesses(visible, RuleCodes.ALWAYS_NULL_DEREFERENCE_RULE_CODE, RuleCodes.NULL_UNBOXING_RULE_CODE);
        mergeAccesses(visible, RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE, RuleCodes.UNCHECKED_SEARCH_INDEX_RULE_CODE);
        mergeAccesses(visible, RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE, RuleCodes.INDEX_WITHOUT_LENGTH_CHECK_RULE_CODE);
        preferAtSameSite(visible, RuleCodes.UNCHECKED_SEARCH_INDEX_RULE_CODE, RuleCodes.BINARY_SEARCH_SENTINEL_RULE_CODE, false);
        preferAtSameSite(visible, RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE, RuleCodes.CHARACTER_TABLE_INDEX_RULE_CODE, false);
        visible.sort(BY_LOCATION);
        return new Result(ReportPrivacy.protect(context, visible), suppressed, lowConfidence);
    }

    /** У одного запроса могут совпасть предупреждения о findAll, сборе потока и последующей фильтрации.
     * Сравниваем позиции исходного вызова после применения настроек, в том числе для цепочек в несколько строк. */
    public static void mergeQueryWork(List<Violation> visible) {
        Map<FindingEvidence.Origin, Integer> best = new HashMap<>();
        for (int i = 0; i < visible.size(); i++) {
            Violation warning = visible.get(i);
            int rank = queryPriority(warning);
            if (rank > 0) {
                for (FindingEvidence.Origin site : warning.evidence().origins()) {
                    if (site.precise()) {
                        best.merge(site, i, (old, next) -> queryPriority(visible.get(old)) >= rank ? old : next);
                    }
                }
            }
        }
        if (best.isEmpty()) {
            return;
        }
        Set<Violation> duplicates = new HashSet<>();
        for (Violation warning : visible) {
            int rank = queryPriority(warning);
            if (rank == 0) {
                continue;
            }
            Integer index = best.get(warning.evidence().origins().getFirst());
            Violation primary = visible.get(index);
            if (queryPriority(primary) > rank) {
                visible.set(index, OperationFindings.linked(primary, warning));
                duplicates.add(warning);
            }
        }
        visible.removeIf(duplicates::contains);
    }

    public static int queryPriority(Violation warning) {
        List<FindingEvidence.Origin> origins = warning.evidence().origins();
        if (origins.isEmpty() || !origins.getFirst().precise()) {
            return 0;
        }
        return switch (warning.ruleCode()) {
            case RuleCodes.LIST_LOADED_FOR_COUNT_RULE_CODE, RuleCodes.IN_MEMORY_LIMIT_AFTER_QUERY_RULE_CODE,
                    RuleCodes.IN_MEMORY_AGGREGATE_RULE_CODE -> 5;
            case RuleCodes.IN_MEMORY_FILTERING_RULE_CODE -> 4;
            case RuleCodes.FIND_ALL_WITHOUT_PAGING_RULE_CODE -> 3;
            case RuleCodes.UNBOUNDED_DAO_RESULT_RULE_CODE -> 2;
            case RuleCodes.COLLECT_UNBOUNDED_STREAM_RULE_CODE -> 1;
            default -> 0;
        };
    }

    /** Подавленная или отключённая специализированная проверка не скрывает общее предупреждение. */
    public static void preferSpecializedRules(List<Violation> visible) {
        Map<String, Set<FindingEvidence.Origin>> candidates = new HashMap<>();
        for (Violation warning : visible) {
            String primary = warning.evidence().preferredRule();
            if (!primary.isEmpty()) {
                candidates.computeIfAbsent(primary, ignored -> new HashSet<>());
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        for (Violation warning : visible) {
            Set<FindingEvidence.Origin> sites = candidates.get(warning.ruleCode());
            if (sites != null) {
                FindingEvidence.Origin site = FindingEvidence.Origin.of(warning);
                if (site.precise()) {
                    sites.add(site);
                }
            }
        }
        visible.removeIf(warning -> !warning.evidence().preferredRule().isEmpty()
                && candidates.get(warning.evidence().preferredRule()).contains(FindingEvidence.Origin.of(warning)));
    }

    /** Предупреждение в методе избыточно, только если подтверждены все его опасные вызовы. */
    public static void mergeOptionalCalls(List<Violation> visible) {
        Map<FindingEvidence.Origin, Set<FindingEvidence.Origin>> calls = new HashMap<>();
        for (Violation issue : visible) {
            FindingEvidence evidence = issue.evidence();
            if (!RuleCodes.EMPTY_OPTIONAL_ACCESS_RULE_CODE.equals(issue.ruleCode())
                    || issue.confidenceOrDefault() != Confidence.CONFIRMED
                    || evidence.kind() != FindingEvidence.Kind.CALL_CHAIN || evidence.origins().size() != 1) {
                continue;
            }
            FindingEvidence.Origin access = evidence.origins().getFirst();
            FindingEvidence.Origin caller = FindingEvidence.Origin.of(issue);
            if (access.precise() && caller.precise()) {
                calls.computeIfAbsent(access, ignored -> new HashSet<>()).add(caller);
            }
        }
        if (!calls.isEmpty()) {
            visible.removeIf(issue -> RuleCodes.OPTIONAL_MISUSE_RULE_CODE.equals(issue.ruleCode())
                    && !issue.evidence().origins().isEmpty()
                    && calls.getOrDefault(FindingEvidence.Origin.of(issue), Set.of()).containsAll(issue.evidence().origins()));
        }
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
