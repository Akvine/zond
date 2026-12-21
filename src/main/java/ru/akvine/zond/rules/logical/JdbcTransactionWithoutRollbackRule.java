package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;

@Component
public class JdbcTransactionWithoutRollbackRule extends AbstractRule {
    private static final String SET_AUTO_COMMIT = "setAutoCommit";
    private static final String ROLLBACK = "rollback";
    private static final String FALSE = "false";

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
                        && FALSE.equals(call.getArgument(0).toString()))
                .filter(call -> !hasRollback(call) && !TestClasses.isInside(call))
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
        Node connection = connection(start, owner);
        for (MethodCallExpr operation : scope.findAll(MethodCallExpr.class)) {
            if (!ROLLBACK.equals(operation.getNameAsString()) || !operation.getArguments().isEmpty()
                    || Nodes.isInNestedScope(operation, scope)
                    || operation.getBegin().flatMap(begin -> start.getBegin().map(begin::isBefore)).orElse(false)) {
                continue;
            }
            if (start.getScope().isEmpty() && operation.getScope().isEmpty()
                    || connection != null && connection == connection(operation, owner)) {
                return true;
            }
        }
        return false;
    }

    private Node connection(MethodCallExpr call, Node owner) {
        Expression receiver = call.getScope().orElse(null);
        for (int step = 0; receiver != null && step < 8; step++) {
            receiver = Nodes.unwrap(receiver);
            Node declared = LocalTypes.findDeclaration(receiver).orElse(null);
            if (!(receiver instanceof NameExpr name)) {
                return declared;
            }
            Set<Node> definitions = ReachingDefinitions.of(owner).definitionsOf(name).orElse(Set.of());
            if (definitions.size() > 1) {
                return null;
            }
            Node origin = definitions.isEmpty() ? declared : definitions.iterator().next();
            Expression value = origin instanceof VariableDeclarator variable ? variable.getInitializer().orElse(null)
                    : origin instanceof AssignExpr assignment ? assignment.getValue() : null;
            if (!(value instanceof NameExpr) && (value == null || !value.isFieldAccessExpr())) {
                return origin;
            }
            receiver = value;
        }
        return null;
    }
}
