package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheDataFlows;
import ru.akvine.zond.rules.support.cache.CacheRepository;

@Component
public class CachedMissAfterCreationRule extends EnterpriseRule {
    public CachedMissAfterCreationRule() {
        super(RuleCodes.CACHED_MISS_AFTER_CREATION_RULE_CODE,
                "После создания записи в кеше может остаться ответ о её отсутствии",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    private static final Set<String> CACHE_MISS = Set.of("", "false", "#result!=null", "null!=#result",
            "#resultnenull", "nullne#result", "T(java.util.Objects).nonNull(#result)");

    @Override
    public void inspect(Review scan) {
        for (CacheDataFlows.Change change : CacheDataFlows.changes(scan)) {
            CacheFacts.Entry read = change.read().entry();
            if (change.update() != CacheDataFlows.Update.ABSENT || read.operation().manager().rejectsNull()
                    || !CacheRepository.creates(change.method(), change.write()) || !cachesMiss(read)) {
                continue;
            }
            scan.report(change.method(), "Метод " + change.method().getNameAsString()
                    + " меняет данные, но не найдено обновления ключа " + read.region().name()
                    + " после пустого результата " + read.method().getNameAsString()
                    + ". Проверьте сброс на создании или исключите пустые результаты через unless", change.path(scan));
        }
    }

    private boolean cachesMiss(CacheFacts.Entry read) {
        String unless = read.operation().unless().replaceAll("\\s+", "");
        if (!CACHE_MISS.contains(unless)) {
            return false;
        }
        MethodDeclaration method = read.method();
        boolean optional = LocalTypes.typeName(method.getType()).equals("Optional");
        boolean nullable = Annotations.has(method, "Nullable");
        for (ReturnStmt statement : method.findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(statement, method) || ConstantValues.isUnreachable(statement, method)
                    || statement.getExpression().isEmpty()) {
                continue;
            }
            Expression value = Nodes.unwrap(statement.getExpression().orElseThrow());
            if (value.isNullLiteralExpr() || nullable || optional && emptyPossible(value)
                    || value.findFirst(MethodCallExpr.class, call -> Evidence.named(call, "orElse")
                    && call.getArguments().size() == 1 && call.getArgument(0).isNullLiteralExpr()).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private boolean emptyPossible(Expression result) {
        Expression value = LocalTypes.stableLocal(result).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(result);
        return !(value instanceof MethodCallExpr call && Evidence.named(call, "of")
                && Evidence.receiver(call).endsWith("Optional"));
    }
}
