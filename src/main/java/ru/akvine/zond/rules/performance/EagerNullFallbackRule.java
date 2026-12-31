package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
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
import ru.akvine.zond.rules.support.LibrarySymbols;

import java.util.ArrayList;
import java.util.List;

@Component
public class EagerNullFallbackRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.EAGER_NULL_FALLBACK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет лишние запросы и операции с данными в Objects.requireNonNullElse";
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
                if (!call.getNameAsString().equals("requireNonNullElse") || call.getArguments().size() != 2
                        || !LibrarySymbols.on(call, "java.util.Objects") || FallbackConditions.isNull(call.getArgument(0))
                        || !FallbackWork.active(call)) {
                    continue;
                }
                Expression value = FallbackWork.value(call, 1);
                FallbackWork.Work costly = work.eager(value, node -> FallbackConditions.guardedNull(node, call));
                if (costly != null) {
                    Violation risk = violation(source, call.getName(), "При подготовке запасного значения выполняется "
                            + costly.operation() + " даже при ненулевом первом аргументе."
                            + " Если результат нужен только при null, рассмотрите Objects.requireNonNullElseGet."
                            + " Проверьте побочные эффекты и сохраните требование ненулевого результата.")
                            .withConfidence(Confidence.PROBABLE);
                    findings.add(costly.explain(risk, "проверка первого аргумента на null", explainPaths()));
                }
            }
        }
        return findings;
    }
}
