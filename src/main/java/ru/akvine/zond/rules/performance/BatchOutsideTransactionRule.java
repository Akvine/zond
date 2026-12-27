package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.JdbcBatchEnvironment;
import ru.akvine.zond.rules.files.JdbcDatabases;
import ru.akvine.zond.rules.files.LiquibaseTaskModes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.JdbcBatchRows;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcStatementBatch;
import ru.akvine.zond.rules.support.JdbcStatementBatch.AutoCommit;
import ru.akvine.zond.rules.support.LiquibaseBatchConnection;
import ru.akvine.zond.rules.support.SpringContexts;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Пакет выполняется вне транзакции, то есть в режиме автофиксации. MySQL, MariaDB, SQL Server и SQLite в этом
 * режиме фиксируют каждую строку пакета отдельно: журнал сбрасывается на диск столько раз, сколько строк.
 * В одной транзакции сброс один. PostgreSQL и Oracle выполняют пакет одной неявной транзакцией, для них разницы
 * в скорости нет - правило молчит, когда проект работает только с ними.
 */
@Component
public class BatchOutsideTransactionRule extends AbstractContextRule {
    // Базы, которые в режиме автофиксации фиксируют каждую строку пакета
    private static final Set<String> COMMIT_PER_ROW = Set.of(
            JdbcDatabases.MYSQL, JdbcDatabases.MARIADB, JdbcDatabases.SQL_SERVER, JdbcDatabases.SYBASE,
            JdbcDatabases.SQLITE);
    public record Advice(String text, boolean uncertain) {
    }

    private static final String TEMPLATE_ADVICE = "выполняйте пакет в одной транзакции - @Transactional"
            + " или TransactionTemplate";
    private static final String CONNECTION_ADVICE = "вызовите setAutoCommit(false) до пакета и commit() после";

    @Override
    public String code() {
        return RuleCodes.BATCH_OUTSIDE_TRANSACTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет batchUpdate и executeBatch вне транзакции: в режиме автофиксации MySQL,"
                + " SQL Server и SQLite фиксируют каждую строку пакета отдельно";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        CallGraph graph = CallGraph.of(context.sources());
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : context.sources()) {
            if (TestPaths.isTest(source.path())) {
                continue;
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                Optional<Advice> advice = advice(call, graph);
                if (advice.isEmpty() || CodeContexts.isStartup(call)) {
                    continue;
                }
                Set<String> databases = JdbcBatchEnvironment.of(context).databases(source.path());
                boolean commitsPerRow = databases.stream().anyMatch(COMMIT_PER_ROW::contains);
                if (!databases.isEmpty() && !commitsPerRow) {
                    continue;
                }
                Optional<String> task = LiquibaseBatchConnection.task(call, graph);
                if (task.isPresent()) {
                    violations.add(liquibaseAdvice(context, source, call, task.get()));
                    continue;
                }
                Violation violation = violation(source.path(),
                        call.getBegin().map(position -> position.line).orElse(1),
                        "Для '" + call.getScope().get() + "." + call.getNameAsString() + "(...)' не видна общая"
                                + " транзакция. При autoCommit возможна отдельная фиксация операций в пакете."
                                + " Проверьте драйвер, источник данных и границы транзакции. При необходимости "
                                + advice.get().text());
                // С какой базой работает проект, не видно: PostgreSQL и Oracle транзакция пакет не ускорит
                violations.add(commitsPerRow && !advice.get().uncertain() ? violation
                        : violation.withConfidence(Confidence.SUSPICION));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private Violation liquibaseAdvice(ScanContext context, SourceFile source, MethodCallExpr call, String task) {
        Optional<LiquibaseTaskModes.Registration> registration = LiquibaseTaskModes.of(context).unique(task, source.path());
        String mode = registration.map(LiquibaseTaskModes.Registration::mode).orElse("");
        String detail;
        if ("false".equalsIgnoreCase(mode)) {
            detail = "В найденном changeSet задано runInTransaction=false.";
        } else if ("true".equalsIgnoreCase(mode)) {
            detail = "В найденном changeSet действует runInTransaction=true. Проверьте поддержку транзакций для DDL.";
        } else {
            detail = "Проверьте runInTransaction у исполняемого changeSet и поддержку транзакций для DDL.";
        }
        int line = call.getBegin().map(position -> position.line).orElse(1);
        Violation result = violation(source.path(), line, "Пакет использует соединение Liquibase. " + detail
                + " Если autoCommit включён, операции в пакете могут фиксироваться отдельно.")
                .withConfidence(Confidence.SUSPICION);
        if (!explainPaths() || registration.isEmpty()) {
            return result;
        }
        LiquibaseTaskModes.Registration entry = registration.get();
        return result.withSteps(List.of(
                new Violation.Step(entry.path(), entry.line(), "Регистрация customChange в Liquibase", 0),
                new Violation.Step(source.path(), line, "Запись через соединение миграции", 0)));
    }

    private Optional<Advice> advice(MethodCallExpr call, CallGraph graph) {
        if (JdbcBatches.isBatchUpdate(call)) {
            if (JdbcBatchRows.atMostOne(call) || TransactionScopes.isInTransaction(call, graph)) {
                return Optional.empty();
            }
            return Optional.of(new Advice(TEMPLATE_ADVICE, false));
        }
        if (!JdbcBatches.isExecuteBatch(call)) {
            return Optional.empty();
        }
        Optional<JdbcStatementBatch> batch = JdbcStatementBatch.of(call);
        if (batch.isEmpty()) {
            return Optional.empty();
        }
        AutoCommit state = batch.get().autoCommit();
        if (state == AutoCommit.DISABLED || state == AutoCommit.EXTERNAL || batch.get().atMostOne()) {
            return Optional.empty();
        }
        // Ручная транзакция другого соединения не защищает этот statement.
        boolean manual = call.findAncestor(MethodDeclaration.class)
                .map(method -> graph.contexts().of(method).at(call) == SpringContexts.Scope.MANUAL)
                .orElse(false);
        if (state != AutoCommit.ENABLED && !manual && TransactionScopes.isInTransaction(call, graph)) {
            return Optional.empty();
        }
        return Optional.of(new Advice(CONNECTION_ADVICE, state == AutoCommit.UNCERTAIN));
    }
}
