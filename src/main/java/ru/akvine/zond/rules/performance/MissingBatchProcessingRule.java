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
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class MissingBatchProcessingRule extends AbstractRule {
    private static final String UPDATE = "update";
    private static final String EXECUTE_UPDATE = "executeUpdate";

    private static final Set<String> QUERY_TYPES = Set.of("Query", "TypedQuery", "MutationQuery", "NativeQuery");
    private static final Set<String> ENTITY_MANAGER_TYPES = Set.of("EntityManager", "Session");

    private static final Pattern ENTITY_MANAGER =
            Pattern.compile("^(em|session)$|.*entitymanager.*", Pattern.CASE_INSENSITIVE);
    private static final Set<String> ENTITY_MANAGER_WRITES = Set.of("persist", "merge");

    @Override
    public String code() {
        return RuleCodes.MISSING_BATCH_PROCESSING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет запись в БД по одному элементу в цикле через JdbcTemplate, Statement"
                + " и EntityManager";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // Вызовы репозиториев в цикле ловит отдельное правило
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(Loops::isRepeated)
                .flatMap(call -> findAdvice(call)
                        .filter(advice -> !DatabasePartitions.bindsChunk(call))
                        .map(advice -> report(sourceFile, call, advice))
                        .stream())
                .toList();
    }

    private Violation report(SourceFile file, MethodCallExpr call, String advice) {
        String expression = "'" + call.getScope().orElseThrow() + "." + call.getNameAsString() + "(...)' в цикле. ";
        if (DatabaseExecution.managedChange(call) || ENTITY_MANAGER_WRITES.contains(call.getNameAsString())) {
            return violation(file, call, expression + "Изменения могут быть отложены до flush или объединены."
                    + " Проверьте фактический размер пакета и необходимость вызова для уже управляемых объектов.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, call, expression + "Возможна отдельная команда SQL для каждого элемента. "
                + "Для пакетной записи " + advice);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    /**
     * @return как сделать то же пакетно, если вызов - поэлементная запись в БД
     */
    private Optional<String> findAdvice(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return Optional.empty();
        }

        Expression scope = call.getScope().get();
        String receiver = MethodCalls.receiverName(scope);
        String method = call.getNameAsString();
        if (UPDATE.equals(method) && JdbcBatches.isJdbcTemplate(scope)) {
            return Optional.of("используйте batchUpdate(...)");
        }
        if (EXECUTE_UPDATE.equals(method) && isUpdateStatement(scope, receiver)) {
            return Optional.of("используйте addBatch() и executeBatch()");
        }
        if (ENTITY_MANAGER_WRITES.contains(method) && isManager(scope, receiver)) {
            return Optional.of("включите hibernate.jdbc.batch_size и делайте flush() / clear() пачками");
        }
        return Optional.empty();
    }

    private boolean isUpdateStatement(Expression scope, String receiver) {
        String type = LocalTypes.typeOf(scope).orElse("");
        if (QUERY_TYPES.contains(type)) {
            return persistenceContract(scope, type) || JdbcReceivers.contract(scope, type, "org.hibernate.query." + type);
        }
        if (JdbcReceivers.statement(scope)) {
            return true;
        }
        return Types.isKindOf(scope, QUERY_TYPES).orElseGet(() -> type.isEmpty() && !Repositories.isRepository(receiver));
    }

    private boolean isManager(Expression scope, String receiver) {
        String type = LocalTypes.typeOf(scope).orElse("");
        if (type.equals("EntityManager")) {
            return persistenceContract(scope, type);
        }
        if (type.equals("Session")) {
            return JdbcReceivers.contract(scope, type, "org.hibernate.Session");
        }
        return LocalTypes.isAnyOf(scope, ENTITY_MANAGER_TYPES, () -> ENTITY_MANAGER.matcher(receiver).matches());
    }

    private boolean persistenceContract(Expression scope, String type) {
        return JdbcReceivers.contract(scope, type, "jakarta.persistence." + type)
                || JdbcReceivers.contract(scope, type, "javax.persistence." + type);
    }
}
