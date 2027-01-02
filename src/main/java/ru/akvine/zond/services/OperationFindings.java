package ru.akvine.zond.services;

import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.FindingEvidence.Origin;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Объединение срабатываний после фильтрации, когда известен весь путь к одной операции. */
public final class OperationFindings {
    private OperationFindings() {
    }

    public static void mergeWrites(List<Violation> visible) {
        Map<List<Origin>, Integer> writes = new HashMap<>();
        for (int i = 0; i < visible.size(); i++) {
            Violation issue = visible.get(i);
            if (!RuleCodes.MISSING_BATCH_PROCESSING_RULE_CODE.equals(issue.ruleCode())) {
                continue;
            }
            List<Origin> path = issue.evidence().origins();
            if (!path.isEmpty() && path.stream().allMatch(Origin::precise)
                    && (issue.evidence().basis() != FindingEvidence.Kind.CALL_CHAIN || path.size() > 1)) {
                writes.putIfAbsent(path, i);
            }
        }
        if (writes.isEmpty()) {
            return;
        }
        Map<Integer, Violation> replacements = new HashMap<>();
        Set<Violation> duplicates = new HashSet<>();
        for (Violation issue : visible) {
            if (!RuleCodes.REPOSITORY_CALL_IN_LOOP_RULE_CODE.equals(issue.ruleCode())) {
                continue;
            }
            List<Origin> path = new ArrayList<>();
            path.add(Origin.of(issue));
            path.addAll(issue.evidence().origins());
            Integer index = writes.get(path);
            if (index != null) {
                Violation specific = visible.get(index);
                Violation combined = specific.confidenceOrDefault().isAtLeast(issue.confidenceOrDefault())
                        ? linked(specific, issue) : linked(issue, specific);
                replacements.put(index, combined);
                duplicates.add(issue);
            }
        }
        if (!duplicates.isEmpty()) {
            replacements.forEach(visible::set);
            visible.removeIf(duplicates::contains);
        }
    }

    public static Violation linked(Violation primary, Violation secondary) {
        List<String> related = new ArrayList<>(secondary.evidence().relatedRules());
        related.add(secondary.ruleCode());
        related.remove(primary.ruleCode());
        return primary.withEvidence(primary.evidence().relatedTo(related));
    }
}
