package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class QueueSizeInLoopRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.QUEUE_SIZE_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный линейный подсчёт элементов связной конкурентной очереди";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        QueueSizes sizes = new QueueSizes(sources, targetJava());
        if (!sizes.present()) {
            return List.of();
        }
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                MembershipSources.Repeated match = sizes.repeated(call);
                if (match == null) {
                    continue;
                }
                Violation risk = violation(source, call.getName(),
                        "Метод size() проходит по узлам конкурентной очереди. Повторный подсчёт в цикле может"
                                + " потребовать O(N×M) операций. Для проверки пустоты используйте isEmpty(),"
                                + " для извлечения — результат poll(). При конкурентных изменениях размер"
                                + " не гарантирует наличия следующего элемента.");
                findings.add(MembershipTrace.explain(risk, sizes.inputs(), match, explainPaths(),
                        "очередь с линейным подсчётом", "вызов метода подсчёта", "полный обход очереди"));
            }
        }
        return findings;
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
