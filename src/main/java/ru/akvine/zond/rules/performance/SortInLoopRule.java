package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class SortInLoopRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.SORT_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет повторную сортировку одних данных в цикле и при добавлении элементов по одному";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        SortRepetition repetitions = new SortRepetition(sources, targetJava(), inputs(sources));
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                InPlaceSort sort = InPlaceSort.find(call);
                if (sort == null) {
                    continue;
                }
                SortRepetition.Match match = repetitions.find(sort);
                if (match != null) {
                    findings.add(report(source, sort, match, steps));
                }
            }
        }
        return findings;
    }

    public Violation report(SourceFile file, InPlaceSort sort, SortRepetition.Match match, DataSteps steps) {
        String name = Nodes.receiverLabel(sort.input());
        String action = match.insertion() != null
                ? "Список '" + name + "' сортируют заново после каждой вставки. Если порядок нужен только в конце,"
                + " отсортируйте один раз после цикла. Для текущего минимума подходит PriorityQueue,"
                + " для уникальных элементов без повторов — TreeSet. Сохраните значимые дубликаты."
                : "Сортировка '" + name + "' повторяется. Если порядок сравнения не меняется,"
                + " выполните сортировку один раз перед циклом или при первом обращении,"
                + " чтобы сохранить поведение при пустом входе.";
        Violation finding = violation(file, sort.site().getName(), action);
        if (steps == null) {
            return finding;
        }
        steps.add(match.execution().loop(), "Обход с повторным использованием одних данных");
        for (Expression hop : match.execution().path()) {
            steps.add(hop, "Вызов обработчика");
        }
        if (match.insertion() != null) {
            steps.add(match.insertion(), "Добавление в тот же список");
        }
        steps.add(sort.site(), "Повторная сортировка");
        return steps.finish(finding);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
