package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.MembershipSources.Access;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;

@Component
public class ListShiftInLoopRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.LIST_SHIFT_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторную вставку и удаление в начале списка со сдвигом оставшихся элементов";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        MembershipSources inputs = inputs(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                Access kind = modification(call);
                if (kind == null || call.getScope().isEmpty() || TestClasses.isInside(call)) {
                    continue;
                }
                Expression list = call.getScope().orElseThrow();
                Origin receiver = inputs.expression(list, kind, call, 0);
                Repeated match = inputs.repeated(call, receiver);
                if (match == null || ListEdits.iteratesOver(match.loop(), list)) {
                    continue;
                }
                Violation risk = violation(source, call.getName(), message(call, kind));
                if (!match.origin().linear()) {
                    risk = risk.withConfidence(Confidence.SUSPICION);
                }
                findings.add(MembershipTrace.explain(risk, inputs, match, explainPaths(),
                        "изменяемый список", "вызов метода изменения", "сдвиг элементов"));
            }
        }
        return findings;
    }

    public static Access modification(MethodCallExpr call) {
        int arguments = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "removeFirst" -> arguments == 0 ? Access.SHIFT : null;
            case "addFirst" -> arguments == 1 ? Access.INSERT : null;
            case "remove" -> arguments == 1 && ListEdits.fixedIndex(call) && ListEdits.indexed(call)
                    ? Access.SHIFT : null;
            case "add", "addAll" -> arguments == 2 && ListEdits.fixedIndex(call) ? Access.INSERT : null;
            default -> null;
        };
    }

    public static String message(MethodCallExpr call, Access kind) {
        boolean head = call.getNameAsString().endsWith("First") || IterationBounds.nonNegative(call.getArgument(0)) == 0;
        String cost = "В списке на основе массива " + ListEdits.label(call)
                + " сдвигает оставшиеся элементы. Серия таких операций может потребовать O(N²) перемещений. ";
        if (!head) {
            return cost + "Обработайте диапазон за один проход и перенесите результат целиком.";
        }
        if (kind == Access.SHIFT) {
            return cost + "Если нужна очередь, рассмотрите ArrayDeque и pollFirst() с учётом запрета null.";
        }
        return cost + "Рассмотрите ArrayDeque или добавление в конец с одним вызовом Collections.reverse,"
                + " если это сохранит требуемый порядок.";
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
