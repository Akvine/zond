package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public final class GrowingSnapshotRule extends AbstractRule {
    private static final Set<String> OPERATIONS = Set.of("toString", "valueOf", "toByteArray", "substring",
            "subSequence", "copyOf", "toArray", "toList", "collect");

    @Override
    public String code() {
        return RuleCodes.GROWING_SNAPSHOT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное копирование растущего содержимого буфера, коллекции или карты";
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
    public List<Violation> check(SourceFile source) {
        List<Violation> findings = new ArrayList<>();
        Set<String> helpers = copyMethods(source);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if ((!OPERATIONS.contains(name) && !helpers.contains(name)) || Loops.enclosingIteration(call).isEmpty()) {
                continue;
            }
            Snapshot copy = OPERATIONS.contains(name) ? Snapshot.of(call) : null;
            if (copy == null && helpers.contains(name)) {
                copy = AccumulatorCall.snapshot(call);
            }
            review(source, copy, findings);
        }
        for (ObjectCreationExpr copy : source.nodesOf(ObjectCreationExpr.class)) {
            if (copy.getArguments().size() == 1 && Loops.enclosingIteration(copy).isPresent()) {
                review(source, Snapshot.of(copy), findings);
            }
        }
        return findings;
    }

    public static Set<String> copyMethods(SourceFile source) {
        Set<String> names = new HashSet<>();
        for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
            if (method.getBody().isEmpty() || method.getParameters().isEmpty()
                    || !(method.isStatic() || method.isPrivate() || method.isFinal())) {
                continue;
            }
            Expression result = AccumulatorCall.expression(method, true);
            if (result instanceof ObjectCreationExpr || result instanceof MethodCallExpr call
                    && OPERATIONS.contains(call.getNameAsString())) {
                names.add(method.getNameAsString());
            }
        }
        return names;
    }

    public void review(SourceFile source, Snapshot copy, List<Violation> findings) {
        if (!SnapshotGrowth.repeated(copy)) {
            return;
        }
        boolean keyed = copy.kind() == Snapshot.Kind.MAP || copy.kind() == Snapshot.Kind.COLLECTION
                && LocalTypes.typeOf(copy.source()).filter(name -> name.endsWith("Set")).isPresent();
        String when = keyed ? "При добавлении разных ключей или элементов" : "При добавлении равных порций";
        Expression site = copy.site();
        String message = "В цикле целиком копируется растущее содержимое '" + Nodes.text(copy.source()) + "'. "
                + when + " объём работы достигает O(N²). Если промежуточные версии не нужны, получите итог"
                + " один раз после цикла. Для поэтапной обработки передавайте только новые данные";
        Violation finding = violation(source, site instanceof MethodCallExpr call ? call.getName() : site, message);
        findings.add(keyed ? finding.withConfidence(Confidence.SUSPICION) : finding);
    }
}
