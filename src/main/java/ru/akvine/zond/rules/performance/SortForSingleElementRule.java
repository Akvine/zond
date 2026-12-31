package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.SortEnds.End;
import ru.akvine.zond.rules.streams.OrderCallbacks;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class SortForSingleElementRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.SORT_FOR_SINGLE_ELEMENT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет сортировку локального списка, массива или его диапазона только ради крайних элементов";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        OrderCallbacks callbacks = new OrderCallbacks(sources);
        MembershipBounds bounds = new MembershipBounds(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                InPlaceSort sort = InPlaceSort.find(call);
                OwnedSort owned = sort == null ? null : OwnedSort.find(sort, callbacks, bounds);
                if (owned == null) {
                    continue;
                }
                Set<End> ends = new SortEnds(owned).reads();
                if (!ends.isEmpty()) {
                    findings.add(violation(source, call.getName(), message(owned, ends)));
                }
            }
        }
        return findings;
    }

    public String message(OwnedSort owned, Set<End> ends) {
        InPlaceSort sort = owned.sort();
        boolean first = ends.contains(End.FIRST);
        boolean last = ends.contains(End.LAST);
        String name = Nodes.receiverLabel(sort.input());
        String purpose = first && last ? "первого и последнего элементов"
                : first ? "первого элемента" : "последнего элемента";
        String subject = sort.covers(owned.local()) ? "'" + name + "' целиком" : "диапазон массива '" + name + "'";
        String suggestion = "Найдите нужные значения одним проходом в тех же границах";
        if (!sort.array() && first != last) {
            String method = first ? "Collections.min" : "Collections.max";
            suggestion = "Если достаточно значения, используйте " + method
                    + "(" + name + (sort.natural() ? "" : ", comparator") + ")";
        }
        String order = sort.natural() ? "" : " Сохраните исходный компаратор.";
        String tie = last ? " При равных ключах сохраните последний подходящий объект, если важна его идентичность." : "";
        return "Сортируют " + subject + " ради " + purpose + ". " + suggestion
                + " за O(N) с сохранением поведения на пустом входе." + order + tie;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
