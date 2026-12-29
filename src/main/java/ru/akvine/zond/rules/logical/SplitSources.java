package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.IdentityHashMap;
import java.util.Map;

/** Значение массива в точке чтения. Граф определений нужен только для изменяемых ссылок. */
public final class SplitSources {
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private final Map<MethodCallExpr, SplitOperation> operations = new IdentityHashMap<>();

    public SplitOperation resolve(Expression array) {
        Expression origin = LocalTypes.initialExpression(array);
        if (origin instanceof NameExpr name) {
            origin = source(name);
        }
        if (!(origin instanceof MethodCallExpr call) || !call.getNameAsString().startsWith("split")) {
            return null;
        }
        return operations.computeIfAbsent(call, SplitOperation::of);
    }

    public Expression source(NameExpr name) {
        if (!(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)) {
            return name;
        }
        if (local.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return field.isFinal() ? local.getInitializer().map(Nodes::unwrap).orElse(name) : name;
        }
        if (!local.getType().isVarType() && !local.getType().asString().equals("String[]")
                && !local.getType().asString().equals("java.lang.String[]")) {
            return name;
        }
        Node scope = Nodes.enclosingCallable(name).orElse(null);
        return scope == null ? name : definitions.computeIfAbsent(scope, LocalDefinitions::new).source(name);
    }
}
