package ru.akvine.zond.services;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Несколько запросов в одном DAO часто требуют одной проверки плана по одной и той же колонке.
 * Группируем только одинаковые рекомендации после фильтрации и локального подавления. */
public final class IndexFindings {
    private static final int DISPLAY_LIMIT = 12;

    public record Key(Path file, String advice, ErrorLevel level, Confidence confidence) {
    }

    private IndexFindings() {
    }

    public static void merge(List<Violation> visible) {
        Map<Key, List<Violation>> groups = new LinkedHashMap<>();
        for (Violation issue : visible) {
            if (RuleCodes.QUERY_WITHOUT_INDEX_RULE_CODE.equals(issue.ruleCode()) && issue.steps().isEmpty()) {
                Key key = new Key(issue.file(), issue.message(), issue.errorLevel(), issue.confidenceOrDefault());
                groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(issue);
            }
        }
        if (groups.values().stream().noneMatch(group -> group.size() > 1)) {
            return;
        }
        visible.removeIf(issue -> RuleCodes.QUERY_WITHOUT_INDEX_RULE_CODE.equals(issue.ruleCode()) && issue.steps().isEmpty());
        for (List<Violation> group : groups.values()) {
            visible.add(combine(group));
        }
    }

    public static Violation combine(List<Violation> group) {
        if (group.size() == 1) {
            return group.getFirst();
        }
        group.sort(Comparator.comparingInt(Violation::line));
        Violation first = group.getFirst();
        List<Integer> lines = group.stream().map(Violation::line).distinct().toList();
        if (lines.size() == 1) {
            return first;
        }
        String locations = lines.stream().skip(1).limit(DISPLAY_LIMIT).map(String::valueOf).collect(Collectors.joining(", "));
        if (lines.size() > DISPLAY_LIMIT + 1) {
            locations += " и ещё " + (lines.size() - DISPLAY_LIMIT - 1);
        }
        String message = first.message() + " Аналогичный поиск на строках " + locations + ".";
        FindingEvidence proof = first.evidence();
        List<FindingEvidence.Origin> origins = group.stream().map(FindingEvidence.Origin::of).distinct().toList();
        FindingEvidence sites = new FindingEvidence(proof.kind(), proof.column(), proof.endLine(), proof.endColumn(),
                proof.explanation(), origins, proof.preferredRule());
        return new Violation(first.errorLevel(), first.errorType(), first.ruleCode(), first.ruleName(),
                first.file(), first.line(), message, first.confidence(), first.steps(), sites);
    }
}
