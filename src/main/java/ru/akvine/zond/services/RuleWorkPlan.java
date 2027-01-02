package ru.akvine.zond.services;

import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.AbstractUnusedDeclarationRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.security.AbstractDiagnosticRule;

import java.util.ArrayList;
import java.util.List;

/** Во время построения графа другие потоки могут проверять отдельные файлы. Номера относятся к каталогу. */
public final class RuleWorkPlan {
    private final List<Integer> flow = new ArrayList<>();
    private final List<Integer> usages = new ArrayList<>();
    private final List<Integer> diagnostics = new ArrayList<>();
    private final List<List<Integer>> files = new ArrayList<>();
    private final List<List<Integer>> project = new ArrayList<>();

    private RuleWorkPlan() {
    }

    public static List<List<Integer>> schedule(List<Rule> rules) {
        RuleWorkPlan plan = new RuleWorkPlan();
        for (int index = 0; index < rules.size(); index++) {
            plan.add(rules.get(index), index);
        }
        List<List<Integer>> tasks = new ArrayList<>(rules.size());
        if (!plan.flow.isEmpty()) {
            tasks.add(plan.flow);
        }
        tasks.addAll(plan.files);
        tasks.addAll(plan.project);
        return tasks;
    }

    public void add(Rule rule, int index) {
        if (rule instanceof AbstractFlowRule) {
            flow.add(index);
        } else if (rule instanceof AbstractDiagnosticRule) {
            share(diagnostics, index);
        } else if (rule instanceof AbstractUnusedDeclarationRule) {
            share(usages, index);
        } else if (rule instanceof ProjectRule || rule instanceof ContextRule) {
            project.add(List.of(index));
        } else {
            files.add(List.of(index));
        }
    }

    /** На один общий индекс приходится ровно одна задача независимо от числа включённых проверок. */
    public void share(List<Integer> group, int index) {
        if (group.isEmpty()) {
            project.add(group);
        }
        group.add(index);
    }
}
