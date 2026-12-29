package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ElementHistory;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.FieldHistory;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Повторный вызов допустим лишь у простого чтения того же объекта и известных реализаций. */
public final class OptionalGetters {
    private final SourceFile file;
    private CallGraph graph;

    public OptionalGetters(SourceFile file) {
        this.file = file;
    }

    public boolean sameRead(MethodCallExpr tested, MethodCallExpr use, FieldHistory fields) {
        if (!tested.getArguments().isEmpty() || !tested.equals(use) || !Evidence.before(tested, use)) {
            return false;
        }
        Expression scope = use.getScope().orElse(null);
        Node object = null;
        if (scope != null && !scope.isThisExpr()) {
            object = ElementHistory.stableRoot(scope);
            if (object == null || object != ElementHistory.stableRoot(tested.getScope().orElseThrow())) {
                return false;
            }
        }
        MethodDeclaration exact = CallFrame.target(use);
        if (exact != null) {
            return stable(exact, tested, use, object, fields);
        }
        MethodDeclaration method = CallFrame.declared(use);
        if (file == null || method == null || !stable(method, tested, use, object, fields)) {
            return false;
        }
        if (graph == null) {
            graph = CallGraph.of(List.of(file));
        }
        for (MethodDeclaration other : graph.overrides(method)) {
            if (!stable(other, tested, use, object, fields)) {
                return false;
            }
        }
        return true;
    }

    public static boolean stable(MethodDeclaration method, MethodCallExpr tested, MethodCallExpr use,
                                 Node object, FieldHistory fields) {
        BlockStmt body = method.getBody().orElse(null);
        if (body == null || body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)
                || result.getExpression().isEmpty() || !OptionalResults.returnsOptional(method)) {
            return false;
        }
        Expression value = Nodes.unwrap(result.getExpression().get());
        if (value instanceof MethodCallExpr factory && OptionalResults.factory(factory)) {
            if (factory.getArguments().isEmpty()) {
                return factory.getNameAsString().equals("empty");
            }
            if (factory.getArguments().size() != 1 || !(factory.getNameAsString().equals("of")
                    || factory.getNameAsString().equals("ofNullable"))) {
                return false;
            }
            value = Nodes.unwrap(factory.getArgument(0));
            if (value.isLiteralExpr()) {
                return true;
            }
        }
        FieldHistory.Location field = FieldHistory.Location.of(value);
        if (field == null || !field.implicit() || field.declaration().isVolatile()) {
            return false;
        }
        if (field.declaration().isFinal()) {
            return true;
        }
        if (object != null && !field.declaration().isStatic()) {
            field = new FieldHistory.Location(field.field(), object, field.declaration());
        }
        Node owner = Nodes.enclosingCallable(use).orElse(null);
        return owner != null && !Nodes.isInNestedScope(use, owner)
                && fields.previous(field, owner, tested, use, new CallFrame(use), 0) == null;
    }
}
