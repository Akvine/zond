package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Передача единственной записи через параметры помощника или вызванной на месте лямбды. */
public record ContainerEffects(List<Parameter> parameters, Expression operation, List<Expression> arguments) {
    public static ContainerEffects of(MethodCallExpr call) {
        Expression receiver = call.getScope().map(LocalTypes::initialExpression).orElse(null);
        if (receiver instanceof LambdaExpr lambda && (call.getNameAsString().equals("accept")
                || call.getNameAsString().equals("run"))) {
            return of(lambda.getParameters(), lambda.getBody(), call.getArguments());
        }
        MethodDeclaration method = CallFrame.target(call);
        if (method == null || method.getBody().isEmpty()) {
            return null;
        }
        ContainerEffects effect = of(method.getParameters(), method.getBody().get(), call.getArguments());
        for (int step = 0; step < 4 && effect != null && effect.operation() instanceof MethodCallExpr invocation; step++) {
            MethodDeclaration next = CallFrame.target(invocation);
            if (next == null || next.getBody().isEmpty()) {
                break;
            }
            List<Expression> forwarded = new ArrayList<>();
            for (Expression input : invocation.getArguments()) {
                Expression value = effect.substitute(input);
                if (value == null) {
                    return null;
                }
                forwarded.add(value);
            }
            effect = of(next.getParameters(), next.getBody().get(), forwarded);
        }
        return effect;
    }

    public static ContainerEffects of(List<Parameter> parameters, Statement body, List<Expression> args) {
        if (parameters.size() != args.size()) {
            return null;
        }
        if (body instanceof BlockStmt block && block.getStatements().size() == 1) {
            body = block.getStatement(0);
        }
        if (!body.isExpressionStmt()) {
            return null;
        }
        return new ContainerEffects(parameters, Nodes.unwrap(body.asExpressionStmt().getExpression()), args);
    }

    public boolean apply(ContainerCells cells, Predicate<Expression> root, ArgumentFacts facts) {
        if (operation instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getTarget() instanceof ArrayAccessExpr cell && refersTo(cell.getName(), root)) {
            return write(cells, "set", List.of(cell.getIndex(), assignment.getValue()), facts);
        }
        return operation instanceof MethodCallExpr call && call.getScope().filter(scope -> refersTo(scope, root)).isPresent()
                && write(cells, call.getNameAsString(), call.getArguments(), facts);
    }

    public boolean refersTo(Expression source, Predicate<Expression> root) {
        Expression actual = substitute(source);
        return actual != null && root.test(actual);
    }

    public boolean write(ContainerCells cells, String method, List<Expression> inputs, ArgumentFacts facts) {
        List<Expression> values = new ArrayList<>();
        for (Expression input : inputs) {
            Expression value = substitute(input);
            if (value == null) {
                return false;
            }
            values.add(value);
        }
        return cells.apply(method, values, facts);
    }

    public Expression substitute(Expression input) {
        Expression value = Nodes.unwrap(input);
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        for (int i = 0; i < parameters.size(); i++) {
            Parameter parameter = parameters.get(i);
            if (declaration == parameter) {
                return arguments.get(i);
            }
            if (value.findFirst(NameExpr.class, name -> LocalTypes.findDeclaration(name).orElse(null) == parameter).isPresent()) {
                return null;
            }
        }
        return value;
    }
}
