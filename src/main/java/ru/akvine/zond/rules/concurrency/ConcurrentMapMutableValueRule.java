package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AsyncFacts;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ConcurrentMapMutableValueRule extends EnterpriseRule {
    private static final Set<String> CONCURRENT_MAPS = Set.of("ConcurrentMap", "ConcurrentHashMap", "ConcurrentSkipListMap");
    private static final Set<String> MUTABLE_VALUES =
            Set.of("ArrayList", "LinkedList", "HashMap", "HashSet", "TreeSet", "TreeMap", "StringBuilder");

    public ConcurrentMapMutableValueRule() {
        super(RuleCodes.CONCURRENT_MAP_MUTABLE_VALUE_RULE_CODE,
                "Изменяемое значение конкурентной карты используется без синхронизации",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("computeIfAbsent").filter(c -> c.getArguments().size() == 2).filter(c ->
                CONCURRENT_MAPS.contains(receiverType(c))
                        || c.getScope().flatMap(LocalTypes::findInitializer).filter(i -> i.isObjectCreationExpr()
                        && i.asObjectCreationExpr().getType().getNameAsString().startsWith("Concurrent")).isPresent())
                .filter(c -> c.getArgument(1).isLambdaExpr() && c.getArgument(1).asLambdaExpr().getExpressionBody()
                        .filter(e -> e instanceof ObjectCreationExpr o && MUTABLE_VALUES.contains(o.getType().getNameAsString())).isPresent())
                .filter(c -> c.getParentNode().orElse(null) instanceof MethodCallExpr use
                        && use.getScope().orElse(null) == c && AsyncFacts.mutation(use))
                .filter(c -> !CodeContexts.isUnderExplicitLock(c) && method(c).filter(MethodDeclaration::isSynchronized).isEmpty())
                .forEach(c -> scan.report(c, "Изменение значения выполняется после выхода из computeIfAbsent. Проверьте тип коллекции"));
    }
}
