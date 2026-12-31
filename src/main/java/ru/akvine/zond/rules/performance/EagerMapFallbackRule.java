package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class EagerMapFallbackRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.EAGER_MAP_FALLBACK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет запросы и обходы данных, выполняемые до проверки наличия ключа в getOrDefault и putIfAbsent";
    }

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
        List<Violation> findings = new ArrayList<>();
        FallbackWork work = new FallbackWork(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                MapFallback fallback = MapFallback.of(call);
                if (fallback == null || !FallbackWork.active(call)) {
                    continue;
                }
                FallbackWork.Work found = work.eager(FallbackWork.value(call, 1), fallback::onlyOnMiss);
                if (found != null && !fallback.requiresDefault()) {
                    findings.add(report(source, call, found, fallback.dependsOnRepeatedKey()));
                }
            }
        }
        return findings;
    }

    public Violation report(SourceFile source, MethodCallExpr call, FallbackWork.Work found, boolean repeatedKey) {
        String advice = call.getNameAsString().equals("getOrDefault")
                ? " Вычисляйте запасное значение только при отсутствии ключа. Учитывайте записи с null."
                : " Сохраните атомарность обновления и семантику возвращаемого значения."
                + " Избегайте блокирующего ввода-вывода внутри computeIfAbsent.";
        String message = "При подготовке аргумента " + call.getNameAsString() + "() возможна лишняя работа — "
                + found.operation() + ". Java вычисляет аргументы и при наличии ключа." + advice;
        if (repeatedKey) {
            message += " Для новой карты оцените, повторяются ли ключи при обработке данных.";
        }
        Violation risk = violation(source, call.getName(), message)
                .withConfidence(repeatedKey ? Confidence.SUSPICION : Confidence.PROBABLE);
        return found.explain(risk, "проверка наличия записи", explainPaths());
    }
}
