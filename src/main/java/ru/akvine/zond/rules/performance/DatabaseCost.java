package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BatchSlice;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.KeyCardinality;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.SpringDataTypes;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.hibernate.OrmCalls;

import java.util.Set;

/** Обращение к API, SQL-команда и отправка пакета драйвером могут иметь разную кратность. */
public final class DatabaseCost {
    private static final Set<String> FORCE_QUERY = Set.of("Query", "EntityGraph", "NativeQuery", "Lock", "QueryHints");
    private static final Set<String> END_CONTEXT = Set.of("clear", "detach", "evict", "close", "remove", "refresh");
    private final ReadCache cache;
    private final CallGraph graph;
    private final long batchSize;
    private final HibernateSessionCost hibernate;

    public DatabaseCost(ScanContext context, CallGraph graph) {
        this.graph = graph;
        cache = ReadCache.of(context);
        SpringConditions config = SpringConditions.of(context);
        hibernate = new HibernateSessionCost(config);
        batchSize = config.setting("spring.jpa.properties.hibernate.jdbc.batch_size")
                .or(() -> config.setting("hibernate.jdbc.batch_size")).map(Evidence::positive).orElse(-1L);
    }

    public Violation assess(Violation finding, MethodCallExpr call) {
        Node loop = Loops.enclosingIteration(call).orElse(null);
        if (loop == null) {
            return finding;
        }
        MethodDeclaration declaration = graph.declarationOf(call).orElse(null);
        ReadCache.Mode mode = cache.mode(call, declaration);
        if (mode != ReadCache.Mode.NONE) {
            String condition = mode == ReadCache.Mode.CONDITIONAL
                    ? "Условия @Cacheable могут пропускать чтение или запись в кэш."
                    : "Вызов проходит через @Cacheable. При сохранении значений число загрузок зависит от разных ключей.";
            return explain(finding, condition + " Сверьте число промахов и срок жизни записей.", true);
        }
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return finding;
        }
        if (LocalTypes.typeOf(scope).filter("StatelessSession"::equals).isPresent()) {
            return hibernate.stateless(finding, call, batchSize);
        }
        long width = DatabaseExecution.managedChange(call) ? HibernateSessionCost.batchSize(call, batchSize) : -1;
        if (width > 1) {
            return explain(finding, "При N совместимых изменениях и полном заполнении пакетов ориентир по отправкам драйверу"
                    + " равен ceil(N/" + width + "). Ранний flush, разные SQL и генерация ключей могут увеличить число отправок.", true);
        }
        if (loop instanceof ForStmt counter) {
            BatchSlice slice = BatchSlice.of(counter).orElse(null);
            if (slice != null && slice.multiple()) {
                long step = IterationBounds.nonNegative(slice.step());
                String size = step > 1 ? Long.toString(step) : "B";
                return explain(finding, "При полном проходе с шагом " + size
                        + " вызов в теле цикла повторяется по числу пакетов, ориентир ceil(N/" + size + ").", false);
            }
        }
        if (identity(call, scope, declaration) && TransactionScopes.isInTransaction(call, graph)
                && !invalidated(call, loop)) {
            Expression key = call.getArgument(call.getArguments().size() - 1);
            int keys = KeyCardinality.maximum(key, loop);
            String distinct = keys > 0 ? " Для ключа установлена верхняя граница · " + keys + "." : "";
            return explain(finding, "Для уже загруженных сущностей в одном контексте JPA число первичных загрузок"
                    + " зависит от разных идентификаторов." + distinct
                    + " Отсутствующие строки могут запрашиваться повторно.", keys > 0);
        }
        if (call.getNameAsString().equals("findAll") && PageQuery.of(call, graph) != null) {
            return explain(finding, "Получение Page может добавить запрос COUNT, если размер страницы не даёт точного итога.", false);
        }
        return finding;
    }

    public boolean identity(MethodCallExpr call, Expression scope, MethodDeclaration target) {
        if (call.getArguments().size() == 2 && OrmCalls.readsKey(call)
                && Evidence.named(call, "find", "get") && OrmCalls.session(call) != null) {
            return true;
        }
        if (!call.getNameAsString().equals("findById") || call.getArguments().size() != 1
                || !SpringDataTypes.receiver(scope) || target != null && (target.getBody().isPresent()
                || Annotations.hasAny(target, FORCE_QUERY) || TransactionScopes.leavesTransaction(call, target))) {
            return false;
        }
        return ReadSource.direct(call, graph, graph.classes(), cache).filter(ReadSource::identityLookup).isPresent();
    }

    public boolean invalidated(MethodCallExpr lookup, Node loop) {
        Node manager = OrmCalls.session(lookup);
        return loop.findFirst(MethodCallExpr.class, other -> other != lookup
                && END_CONTEXT.contains(other.getNameAsString()) && !ConstantValues.isUnreachable(other, null)
                && (manager == null ? ReadChanges.invalidates(other) : OrmCalls.session(other) == manager)).isPresent();
    }

    public static Violation explain(Violation finding, String explanation, boolean conditional) {
        Confidence confidence = conditional ? Confidence.SUSPICION : finding.confidence();
        return new Violation(finding.errorLevel(), finding.errorType(), finding.ruleCode(), finding.ruleName(),
                finding.file(), finding.line(), finding.message() + " " + explanation, confidence,
                finding.steps(), finding.evidence());
    }
}
