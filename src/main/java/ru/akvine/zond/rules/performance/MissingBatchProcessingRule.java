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

    // JdbcTemplate, Statement и EntityManager узнаем по типу, а если тип определить не удалось - по имени объекта
    private static final Set<String> JDBC_TEMPLATE_TYPES = Set.of(
            "JdbcTemplate", "JdbcOperations", "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations");
    private static final Set<String> STATEMENT_TYPES = Set.of("Statement", "Query");
    private static final Set<String> ENTITY_MANAGER_TYPES = Set.of("EntityManager", "Session");

    private static final Pattern JDBC_TEMPLATE = Pattern.compile(".*jdbctemplate.*", Pattern.CASE_INSENSITIVE);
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
        if (UPDATE.equals(method) && Types.isKindOf(scope, JDBC_TEMPLATE_TYPES)
                .orElseGet(() -> JDBC_TEMPLATE.matcher(receiver).matches())) {
            return Optional.of("используйте batchUpdate(...)");
        }
        if (EXECUTE_UPDATE.equals(method) && Types.isKindOf(scope, STATEMENT_TYPES)
                .orElseGet(() -> !Repositories.isRepository(receiver))) {
            return Optional.of("используйте addBatch() и executeBatch()");
        }
        if (ENTITY_MANAGER_WRITES.contains(method) && Types.isKindOf(scope, ENTITY_MANAGER_TYPES)
                .orElseGet(() -> ENTITY_MANAGER.matcher(receiver).matches())) {
            return Optional.of("включите hibernate.jdbc.batch_size и делайте flush() / clear() пачками");
        }
        return Optional.empty();
    }
}
