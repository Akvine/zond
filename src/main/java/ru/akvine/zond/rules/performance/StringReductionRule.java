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
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.List;

@Component
public class StringReductionRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.STRING_REDUCTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное копирование растущей строки при свёртке потока или группы";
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
        ProjectClasses classes = ProjectClasses.of(sources);
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                DataTraversal traversal = traversal(call);
                if (traversal == null || traversal.small() || LazyPipeline.insideDormantCallback(call)
                        || ConstantValues.isUnreachable(call, null) || !StringReduction.copies(call, traversal, classes)) {
                    continue;
                }
                boolean collector = traversal.kind() == DataTraversal.Kind.COLLECT;
                String operation = collector ? "Collectors.reducing()" : "Stream.reduce()";
                findings.add(violation(source, call.getName(), operation + " повторно копирует накопленную строку."
                        + " При N фрагментах сопоставимой длины в одной последовательной свёртке это O(N²)"
                        + " скопированных символов. Для прямого порядка используйте Collectors.joining() или общий"
                        + " StringBuilder. Сохраните разделители, порядок и результат для пустого входа.")
                        .withConfidence(Confidence.PROBABLE));
            }
        }
        return findings;
    }

    public static DataTraversal traversal(MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (count < 1 || count > 3) {
            return null;
        }
        if (name.equals("reduce") && call.getScope().filter(IterationBounds::isStream).isPresent()) {
            return new DataTraversal(call, call.getScope().orElseThrow(), DataTraversal.Kind.REDUCE);
        }
        if (name.equals("reducing") && LibrarySymbols.on(call, "java.util.stream.Collectors")) {
            return DataCallbacks.collectorUses(call).stream().filter(usage -> !usage.small()).findFirst().orElse(null);
        }
        return null;
    }
}
