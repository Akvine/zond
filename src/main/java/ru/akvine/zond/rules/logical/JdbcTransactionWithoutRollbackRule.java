package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.JdbcRollbackCalls;
import ru.akvine.zond.rules.support.SpringTransactionCallbacks;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;

@Component
public class JdbcTransactionWithoutRollbackRule extends AbstractRule {
    private static final String SET_AUTO_COMMIT = "setAutoCommit";
    private static final String ROLLBACK = "rollback";

    @Override
    public String code() {
        return RuleCodes.JDBC_TRANSACTION_WITHOUT_ROLLBACK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет ручные JDBC-транзакции (setAutoCommit(false)) без rollback";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> SET_AUTO_COMMIT.equals(call.getNameAsString())
                        && call.getArguments().size() == 1
                        && call.getScope().filter(JdbcReceivers::connection).isPresent()
                        && ConstantValues.condition(call.getArgument(0)).filter(value -> !value).isPresent())
                .filter(call -> !TestClasses.isInside(call) && !ConstantValues.isUnreachable(call, sourceFile.unit()))
                .filter(call -> !hasRollback(call))
                .map(call -> violation(sourceFile, call,
                        "После setAutoCommit(false) нет явного rollback() этого соединения."
                                + " Проверьте завершение транзакции при исключении. При возврате соединения"
                                + " в пул поведение зависит от его настроек и драйвера."))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private boolean hasRollback(MethodCallExpr start) {
        Node owner = Nodes.enclosingCallable(start).orElse(null);
        if (owner == null) {
            return false;
        }
        Node scope = start.findAncestor(LambdaExpr.class).map(Node.class::cast).orElse(owner);
        Node connection = JdbcReceivers.receiver(start, owner);
        if (connection == null) {
            return false;
        }
        if (scope == owner && SpringTransactionCallbacks.rollsBack(owner, connection)) {
            return true;
        }
        for (MethodCallExpr operation : scope.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(operation, scope) || !Evidence.before(start, operation)
                    || ConstantValues.isUnreachable(operation, scope)) {
                continue;
            }
            if (JdbcRollbackCalls.delegates(operation, owner, connection)) {
                return true;
            }
            if (JdbcReceivers.receiver(operation, owner) != connection) {
                continue;
            }
            if (ROLLBACK.equals(operation.getNameAsString()) && operation.getArguments().isEmpty()) {
                return true;
            }
            if (SET_AUTO_COMMIT.equals(operation.getNameAsString()) && operation.getArguments().size() == 1
                    && ConstantValues.condition(operation.getArgument(0)).orElse(false)
                    && !Branches.isConditionalWithin(operation, scope)) {
                return false;
            }
        }
        return false;
    }
}
