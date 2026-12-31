package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

/** Общие условия для переносов текста при расширении и сокращении буфера. */
public abstract class BufferShiftRule extends RepeatedSearchRule {
    public abstract boolean insertion();

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        MembershipSources inputs = inputs(sources);
        BufferRepetition repetitions = new BufferRepetition(sources, inputs);
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                BufferEdit edit = BufferEdit.find(call, insertion());
                if (edit == null) {
                    continue;
                }
                MembershipSources.Repeated match = repetitions.find(edit);
                if (match != null) {
                    Violation risk = violation(source, call.getName(), message(edit));
                    if (edit.cost() == BufferEdit.Cost.POSSIBLE) {
                        risk = risk.withConfidence(Confidence.SUSPICION);
                    }
                    findings.add(MembershipTrace.explain(risk, inputs, match, explainPaths(),
                            "исходный буфер", "вызов обработки текста", "сдвиг символов"));
                }
            }
        }
        return findings;
    }

    public String message(BufferEdit edit) {
        String name = Nodes.receiverLabel(edit.receiver());
        String change = edit.call().getNameAsString() + " в '" + name + "' сдвигает оставшиеся символы.";
        String cost = " При большом числе таких правок вдали от конца суммарный объём работы достигает O(N²). ";
        if (edit.cost() == BufferEdit.Cost.PREFIX) {
            String advice = insertion()
                    ? "Соберите фрагменты через addFirst в ArrayDeque и соедините их один раз, сохраняя порядок символов."
                    : "Храните позицию чтения и удалите обработанный префикс один раз.";
            return change + cost + advice;
        }
        return change + cost + "Если известны позиции правок, пройдите исходный текст один раз"
                + " и соберите результат через append. Учитывайте смещение индексов после каждой правки.";
    }
}
