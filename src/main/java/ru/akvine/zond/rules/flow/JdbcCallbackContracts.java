package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ResultSetReaders;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** JdbcTemplate.query с ResultSetExtractor возвращает именно значение обработчика. */
public final class JdbcCallbackContracts {
    private static final Set<String> FACTORIES = Set.of("List", "Set", "Map", "Optional");
    private static final Set<String> COLLECTIONS = Set.of("emptyList", "emptySet", "emptyMap", "singletonList");

    private JdbcCallbackContracts() {
    }

    public static boolean nonNull(MethodCallExpr call, MethodDeclaration target) {
        if (call.getArguments().isEmpty()) {
            return false;
        }
        if (target == null) {
            return direct(call) && nonNullExtractor(call.getArguments().getLast().orElseThrow());
        }
        for (int i = 0; i < target.getParameters().size() && i < call.getArguments().size(); i++) {
            Parameter callback = target.getParameter(i);
            if (LocalTypes.typeName(callback.getType()).equals("ResultSetExtractor")
                    && nonNullExtractor(call.getArgument(i)) && forwardsResult(target, callback)) {
                return true;
            }
        }
        return false;
    }

    private static boolean direct(MethodCallExpr call) {
        if (!call.getNameAsString().equals("query") || call.getArguments().size() < 2) {
            return false;
        }
        DaoApi api = DaoApi.of(call).orElse(null);
        return api == DaoApi.TEMPLATE || api == DaoApi.NAMED_TEMPLATE;
    }

    private static boolean forwardsResult(MethodDeclaration target, Parameter parameter) {
        if (target.getBody().isEmpty() || target.getBody().get().findFirst(AssignExpr.class,
                assign -> LocalTypes.findDeclaration(assign.getTarget()).orElse(null) == parameter).isPresent()) {
            return false;
        }
        List<ReturnStmt> returns = target.getBody().get().findAll(ReturnStmt.class, statement ->
                Nodes.enclosingCallable(statement).orElse(null) == target && !insideLambda(statement, target));
        if (returns.isEmpty()) {
            return false;
        }
        for (ReturnStmt statement : returns) {
            Expression value = statement.getExpression().map(Nodes::unwrap).orElse(null);
            if (!(value instanceof MethodCallExpr invocation) || !direct(invocation)
                    || LocalTypes.findDeclaration(invocation.getArguments().getLast().orElseThrow()).orElse(null) != parameter) {
                return false;
            }
        }
        return true;
    }

    private static boolean insideLambda(Node statement, Node owner) {
        for (Node node = statement; node != null && node != owner; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof MethodDeclaration) {
                return true;
            }
        }
        return false;
    }

    public static boolean nonNullExtractor(Expression expression) {
        Expression callback = ResultSetReaders.source(expression).orElse(null);
        if (!(callback instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        Optional<Expression> body = lambda.getExpressionBody();
        if (body.isPresent()) {
            return nonNullValue(body.get(), 0);
        }
        return allReturnsNonNull(lambda, lambda.getBody());
    }

    public static boolean allReturnsNonNull(Node callable, Node body) {
        List<ReturnStmt> returns = body.findAll(ReturnStmt.class, statement -> !insideLambda(statement, callable));
        return !returns.isEmpty() && returns.stream().allMatch(statement ->
                statement.getExpression().filter(value -> nonNullValue(value, 0)).isPresent());
    }

    private static boolean nonNullValue(Expression expression, int depth) {
        if (depth >= 8) {
            return false;
        }
        Expression value = Nodes.unwrap(expression);
        if (value.isObjectCreationExpr() || value.isArrayCreationExpr() || value.isLiteralExpr() && !value.isNullLiteralExpr()) {
            return true;
        }
        if (value instanceof ConditionalExpr choice) {
            return nonNullValue(choice.getThenExpr(), depth + 1) && nonNullValue(choice.getElseExpr(), depth + 1);
        }
        if (value instanceof MethodCallExpr call && call.getScope().isPresent() && call.getScope().get().isNameExpr()) {
            String type = call.getScope().get().asNameExpr().getNameAsString();
            String method = call.getNameAsString();
            return (FACTORIES.contains(type) && method.equals("of")
                    || type.equals("Optional") && (method.equals("empty") || method.equals("ofNullable"))
                    || type.equals("Collections") && COLLECTIONS.contains(method))
                    && MethodCalls.isStaticCallOn(call, "java.util." + type);
        }
        return LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                .filter(initial -> nonNullValue(initial, depth + 1)).isPresent();
    }
}
