package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.OrderedCycles;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Use;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

@Component
public class PackageCycleRule extends AbstractRule implements ProjectRule {
    private static final String SEPARATOR = ".";

    public record Dependency(SourceFile sourceFile, Node site) {
        public int line() {
            return site.getBegin().map(position -> position.line).orElse(1);
        }
    }

    @Override
    public String code() {
        return RuleCodes.PACKAGE_CYCLE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет пакеты, которые зависят друг от друга взаимно";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<SourceFile> application = new ArrayList<>();
        List<SourceFile> tests = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            (ExecutionSources.test(source) ? tests : application).add(source);
        }
        List<Violation> violations = new ArrayList<>();
        checkCycles(application, violations);
        checkCycles(tests, violations);
        return violations;
    }

    private void checkCycles(List<SourceFile> sourceFiles, List<Violation> violations) {
        if (sourceFiles.size() < 2) {
            return;
        }
        ProjectTypeUses types = new ProjectTypeUses(sourceFiles);
        Modules modules = Modules.of(sourceFiles);
        Map<String, Map<String, Dependency>> edges = new TreeMap<>();
        for (SourceFile source : sourceFiles) {
            String from = ProjectTypeUses.packageName(source);
            for (Use use : types.references(source, ProjectTypeUses.View.SOURCE)) {
                String to = use.target().pack();
                if (isNested(from, to) || modules.areSeparate(source.path(), use.target().file().path())) {
                    continue;
                }
                edges.computeIfAbsent(from, ignored -> new TreeMap<>())
                        .putIfAbsent(to, new Dependency(source, use.site()));
            }
        }
        Map<String, Set<String>> remaining = new TreeMap<>();
        edges.forEach((from, targets) -> targets.forEach((to, first) -> {
            Dependency reverse = edges.getOrDefault(to, Map.of()).get(from);
            if (reverse == null) {
                remaining.computeIfAbsent(from, ignored -> new TreeSet<>()).add(to);
            } else if (from.compareTo(to) < 0) {
                String message = "Пакеты '" + from + "' и '" + to + "' зависят друг от друга. Обратная ссылка в "
                        + reverse.sourceFile().path().getFileName() + ", строка " + reverse.line()
                        + ". Проверьте, можно ли вынести общий контракт или убрать одну из зависимостей.";
                violations.add(report(edges, List.of(from, to), message));
            }
        }));
        indirectCycles(remaining, edges, violations);
    }

    private void indirectCycles(Map<String, Set<String>> remaining, Map<String, Map<String, Dependency>> edges,
                                List<Violation> violations) {
        OrderedCycles order = new OrderedCycles(remaining);
        Set<String> reported = new HashSet<>();
        for (String start : remaining.keySet()) {
            if (reported.contains(start)) {
                continue;
            }
            List<String> cycle = order.firstFrom(start);
            if (cycle.size() >= 3) {
                reported.addAll(cycle);
                violations.add(report(edges, cycle, "Циклическая зависимость пакетов "
                        + String.join(" → ", cycle) + " → " + start + ". Проверьте границы общего контракта."));
            }
        }
    }

    private Violation report(Map<String, Map<String, Dependency>> edges, List<String> cycle, String message) {
        Dependency first = edges.get(cycle.getFirst()).get(cycle.get(1));
        Violation result = violation(first.sourceFile(), first.site(), message)
                .confirmedBySyntax("В коде найдены ссылки на объявления типов по замкнутому пути.");
        if (!explainPaths()) {
            return result;
        }
        List<Violation.Step> steps = new ArrayList<>();
        for (int i = 0; i < cycle.size(); i++) {
            String from = cycle.get(i);
            String to = cycle.get((i + 1) % cycle.size());
            Dependency source = edges.get(from).get(to);
            steps.add(new Violation.Step(source.sourceFile().path(), source.line(), from + " → " + to, 0));
        }
        return result.withSteps(steps);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // Пакет и его подпакет - части одного целого: их взаимная зависимость обычна
    private boolean isNested(String first, String second) {
        return first.equals(second)
                || first.startsWith(second + SEPARATOR)
                || second.startsWith(first + SEPARATOR);
    }
}
