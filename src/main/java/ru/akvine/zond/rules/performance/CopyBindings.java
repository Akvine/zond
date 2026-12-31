package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.IdentityHashMap;
import java.util.Map;

/** Значение локальных ссылок в начале одной итерации. Сохранённая до цикла ссылка не меняется при присваивании. */
public record CopyBindings(AccumulatorLoop loop, AssignExpr write, Node scope, Map<Node, Expression> arguments) {
    private static final int MAX_ALIASES = 12;

    public static CopyBindings at(AccumulatorLoop loop, AssignExpr write) {
        return new CopyBindings(loop, write, loop.iteration(), Map.of());
    }

    public Expression resolve(Expression value) {
        Expression current = Nodes.unwrap(value);
        for (int step = 0; step < MAX_ALIASES && current.isNameExpr(); step++) {
            Node declaration = LocalTypes.findDeclaration(current).orElse(null);
            if (declaration == null || declaration == loop.declaration()) {
                break;
            }
            Expression mapped = arguments.get(declaration);
            if (mapped != null) {
                current = mapped;
            } else if (declaration instanceof VariableDeclarator local && Nodes.isInside(local, scope)
                    && LocalTypes.stableLocal(current).isPresent() && local.getInitializer().isPresent()) {
                current = Nodes.unwrap(local.getInitializer().get());
            } else {
                break;
            }
        }
        return current;
    }

    public boolean original(Expression value) {
        return loop.refersTo(resolve(value));
    }

    public record Forwarded(CopyBindings bindings, Expression result) {
    }

    public Forwarded delegated(MethodCallExpr call) {
        if (scope != loop.iteration() || call.getArguments().stream().noneMatch(this::original)) {
            return null;
        }
        MethodDeclaration method = AccumulatorCall.implementation(call);
        if (method == null) {
            return null;
        }
        BlockStmt body = method.getBody().get();
        if (!(body.getStatements().getLast().orElse(null) instanceof ReturnStmt result)
                || result.getExpression().isEmpty() || body.findFirst(ReturnStmt.class, earlier -> earlier != result
                && !Nodes.isInNestedScope(earlier, body)).isPresent()) {
            return null;
        }
        Map<Node, Expression> actual = new IdentityHashMap<>();
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter formal = method.getParameter(i);
            actual.put(formal, resolve(call.getArgument(i)));
        }
        CopyBindings child = new CopyBindings(loop, write, body, actual);
        return new Forwarded(child, result.getExpression().get());
    }
}
