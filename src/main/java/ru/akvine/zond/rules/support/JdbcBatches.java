package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Пакетная запись через JDBC: {@code jdbcTemplate.batchUpdate(...)} и {@code statement.executeBatch()}
 */
@UtilityClass
public class JdbcBatches {
    private static final String BATCH_UPDATE = "batchUpdate";
    private static final String ADD_BATCH = "addBatch";
    private static final Set<String> EXECUTE_BATCH = Set.of("executeBatch", "executeLargeBatch");

    // JdbcTemplate узнаем по типу, а если тип определить не удалось - по имени объекта
    private static final Set<String> JDBC_TEMPLATE_TYPES = Set.of(
            "JdbcTemplate", "JdbcOperations", "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations");
    private static final Set<String> NAMED_TEMPLATE_TYPES = Set.of(
            "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations");
    private static final Pattern JDBC_TEMPLATE_NAME =
            Pattern.compile(".*jdbc(template|operations)?$|.*jdbctemplate.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAMED_TEMPLATE_NAME =
            Pattern.compile(".*named.*jdbc.*|.*jdbc.*named.*", Pattern.CASE_INSENSITIVE);

    /**
     * @return true для объекта JdbcTemplate либо NamedParameterJdbcTemplate
     */
    public boolean isJdbcTemplate(Expression scope) {
        if (LocalTypes.typeOf(scope).filter(JDBC_TEMPLATE_TYPES::contains).isPresent()) {
            return hasSpringContract(scope);
        }
        return LocalTypes.isAnyOf(scope, JDBC_TEMPLATE_TYPES,
                () -> JDBC_TEMPLATE_NAME.matcher(MethodCalls.receiverName(scope)).matches());
    }

    /**
     * @return true для объекта NamedParameterJdbcTemplate: параметры запроса у него заданы именами
     */
    public boolean isNamedTemplate(Expression scope) {
        return LocalTypes.isAnyOf(scope, NAMED_TEMPLATE_TYPES,
                () -> NAMED_TEMPLATE_NAME.matcher(MethodCalls.receiverName(scope)).matches());
    }

    /** Подтверждает принадлежность к Spring JDBC до применения контракта конкретной перегрузки. */
    public boolean hasSpringContract(Expression scope) {
        String name = LocalTypes.typeOf(scope).orElse("");
        if (!JDBC_TEMPLATE_TYPES.contains(name)) {
            return false;
        }
        String owner = NAMED_TEMPLATE_TYPES.contains(name)
                ? "org.springframework.jdbc.core.namedparam." + name
                : "org.springframework.jdbc.core." + name;
        return JdbcReceivers.contract(scope, name, owner);
    }

    /** Для подтверждённой диагностики требуется разрешённый тип, полное имя или импорт Spring. */
    public boolean explicitNamedContract(Expression scope) {
        String name = LocalTypes.typeOf(scope).orElse("");
        return NAMED_TEMPLATE_TYPES.contains(name)
                && LibraryTypes.isType(scope, "org.springframework.jdbc.core.namedparam." + name);
    }

    /**
     * @return true для вызова jdbcTemplate.batchUpdate(...)
     */
    public boolean isBatchUpdate(MethodCallExpr call) {
        return BATCH_UPDATE.equals(call.getNameAsString())
                && call.getScope().filter(JdbcBatches::isJdbcTemplate).isPresent();
    }

    /**
     * @return true для вызова statement.executeBatch()
     */
    public boolean isExecuteBatch(MethodCallExpr call) {
        return EXECUTE_BATCH.contains(call.getNameAsString()) && call.getArguments().isEmpty()
                && call.getScope().filter(JdbcReceivers::statement).isPresent();
    }

    /**
     * @return true, если рабочий код проекта пишет в базу пакетами через JDBC
     */
    public boolean isUsedIn(List<SourceFile> sources) {
        return sources.stream()
                .filter(source -> !TestPaths.isTest(source.path()))
                .anyMatch(JdbcBatches::writes);
    }

    public boolean writes(SourceFile source) {
        return source.nodesOf(MethodCallExpr.class).stream().anyMatch(call ->
                ADD_BATCH.equals(call.getNameAsString()) && call.getScope().filter(JdbcReceivers::statement).isPresent()
                        || isBatchUpdate(call) && !JdbcBatchRows.empty(call));
    }

    /** Для неизвестного SQL сохраняем рекомендацию с оговоркой об INSERT. */
    public boolean mayInsertMultipleRows(SourceFile source) {
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (isBatchUpdate(call) && !call.getArguments().isEmpty() && !JdbcBatchRows.atMostOne(call)) {
                if (mayInsert(call.getArgument(0))) {
                    return true;
                }
                // Перегрузка batchUpdate(String... sql) может содержать команды разных видов.
                for (int index = 1; index < call.getArguments().size(); index++) {
                    Expression argument = call.getArgument(index);
                    if (LocalTypes.typeOf(argument).filter("String"::equals).isPresent() && mayInsert(argument)) {
                        return true;
                    }
                }
            }
            if (isExecuteBatch(call) && JdbcStatementBatch.of(call)
                    .map(batch -> !batch.atMostOne() && batch.sql().map(JdbcBatches::mayInsert).orElse(true))
                    .orElse(true)) {
                return true;
            }
        }
        return false;
    }

    private boolean mayInsert(Expression expression) {
        return new QueryConstants().resolve(expression).map(sql -> {
            SqlTokens tokens = SqlTokens.parse(sql);
            String command = tokens.symbol(tokens.command());
            return !tokens.singleStatement() || !Set.of("update", "delete", "select").contains(command);
        }).orElse(true);
    }
}
