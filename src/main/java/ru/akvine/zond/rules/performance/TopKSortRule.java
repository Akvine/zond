package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;

import java.util.ArrayList;
import java.util.List;

@Component
public class TopKSortRule extends AbstractRule implements ProjectRule {
    private static final RuleParameter MAX_SIZE = new RuleParameter("max-prefix-size", 256,
            "Максимальное число первых записей с учётом skip, при котором предлагается ограниченный отбор");
    private int targetJava;

    @Value("${zond.scan.target-java:0}")
    public void setTargetJava(int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_SIZE);
    }

    @Override
    public String code() {
        return RuleCodes.TOP_K_SORT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет сортировку всего потока ради небольшой страницы или нескольких первых элементов";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        int threshold = value(MAX_SIZE);
        for (SourceFile source : sources) {
            inspect(source, sources, threshold, findings);
        }
        return findings;
    }

    public void inspect(SourceFile source, List<SourceFile> sources, int threshold, List<Violation> findings) {
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("sorted")) {
                continue;
            }
            SortedPrefix window = SortedPrefix.find(call, threshold, targetJava);
            if (window == null || ConstantValues.isUnreachable(call, null) || LazyPipeline.insideDormantCallback(call)) {
                continue;
            }
            RankedMap map = RankedMap.find(call, sources);
            if (map != null) {
                findings.add(violation(source, call.getName(), map.advice(window.required())));
                continue;
            }
            String advice = window.required() == 1
                    ? " Если допустимо сохранить только один элемент, рассмотрите min или max за O(N)."
                    : " При N значительно больше K используйте очередь с приоритетом на K элементов за O(N log K)"
                    + " и отсортируйте только результат.";
            findings.add(violation(source, call.getName(), "Для результата достаточно первых K = " + window.required()
                    + " записей, но sorted() может сохранить весь вход и выполнить O(N log N) сравнений." + advice
                    + " Сохраните порядок равных ключей и учтите смещение страницы."));
        }
    }
}
