package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class ExpensiveSortKeyRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.EXPENSIVE_SORT_KEY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный разбор значений и обход данных при каждом сравнении во время сортировки";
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
        SortKeyWork work = new SortKeyWork(sources, targetJava());
        for (SourceFile source : sources) {
            Set<MethodCallExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
            for (LambdaExpr lambda : source.nodesOf(LambdaExpr.class)) {
                if (!lambda.getParameters().isEmpty()) {
                    inspect(source, lambda, work, reported, findings);
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                inspect(source, reference, work, reported, findings);
            }
        }
        return findings;
    }

    public void inspect(SourceFile source, Expression callback, SortKeyWork work, Set<MethodCallExpr> reported,
                        List<Violation> findings) {
        if (!CallbackLoops.special(callback)) {
            return;
        }
        for (DataTraversal traversal : DataCallbacks.executions(callback, targetJava())) {
            MethodCallExpr call = traversal.operation();
            if (traversal.kind() != DataTraversal.Kind.SORT || traversal.small() || reported.contains(call)
                    || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            String key = work.cost(source, callback);
            if (key == null) {
                continue;
            }
            reported.add(call);
            findings.add(violation(source, callback, "В компараторе выполняется " + key
                    + ". При сортировке N элементов число вычислений ключа может вырасти до O(N log N)."
                    + " Если ключ стабилен, вычислите его один раз на элемент и сортируйте по готовым значениям."
                    + " Сохраните порядок равных ключей и обработку null."));
        }
    }
}
