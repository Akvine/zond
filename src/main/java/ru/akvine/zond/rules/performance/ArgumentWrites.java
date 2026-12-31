package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;
import java.util.regex.Pattern;

/** Отслеживает изменение переданного объекта, включая запись в элемент массива и через представление карты. */
public final class ArgumentWrites {
    private static final int MAX_CALLS = 3;
    private static final int MAX_VISITS = 192;
    private static final Set<String> VIEWS = Set.of("keySet", "entrySet", "values", "iterator", "listIterator",
            "descendingMap", "subMap", "tailMap", "headMap", "subList", "navigableKeySet", "next", "reversed");
    private static final Pattern MODIFY = Pattern.compile(
            "(?:set|add|put|clear|remove|delete|replace|compute|modify|increment|decrement|reset|sort|offer|poll"
                    + "|push|pop|append|insert|merge|swap|update|getAnd|retain|write)(?:[A-Z].*)?");
    private int visits;

    public static boolean setter(MethodCallExpr call) {
        return MODIFY.matcher(call.getNameAsString()).matches();
    }

    public static boolean step(UnaryExpr expression) {
        return switch (expression.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    public static Expression root(Expression target) {
        Expression value = Nodes.unwrap(target);
        for (int step = 0; step < 12; step++) {
            if (value.isFieldAccessExpr() && !value.asFieldAccessExpr().getScope().isThisExpr()) {
                value = Nodes.unwrap(value.asFieldAccessExpr().getScope());
            } else if (value.isArrayAccessExpr()) {
                value = Nodes.unwrap(value.asArrayAccessExpr().getName());
            } else if (value instanceof MethodCallExpr call && call.getScope().isPresent()) {
                value = Nodes.unwrap(call.getScope().get());
            } else {
                Expression initial = LocalTypes.aliasReference(value);
                if (initial == value) {
                    Expression from = LocalTypes.stableLocal(value).flatMap(variable -> variable.getInitializer())
                            .map(Nodes::unwrap).orElse(null);
                    if (from instanceof MethodCallExpr call && VIEWS.contains(call.getNameAsString())
                            && call.getScope().isPresent()) {
                        value = Nodes.unwrap(call.getScope().get());
                        continue;
                    }
                    break;
                }
                value = initial;
            }
        }
        return value;
    }

    public static Node binding(Expression target) {
        return LocalTypes.findDeclaration(root(target)).orElse(null);
    }

    public static MethodDeclaration target(MethodCallExpr call) {
        MethodDeclaration resolved = Types.declaration(call).orElse(null);
        if (resolved == null && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())
                && Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner) {
            return MethodCalls.findCallee(call, owner).orElse(null);
        }
        return resolved;
    }

    public boolean modifies(MethodCallExpr call, int index) {
        return modifies(target(call), index, MAX_CALLS);
    }

    public boolean modifies(MethodDeclaration method, int index, int depth) {
        if (depth <= 0 || method == null || method.getParameters().size() <= index || method.getBody().isEmpty()) {
            return false;
        }
        Node parameter = method.getParameter(index);
        for (Node node : method.getBody().orElseThrow().findAll(Node.class, candidate -> candidate instanceof MethodCallExpr
                || candidate instanceof AssignExpr || candidate instanceof UnaryExpr)) {
            if (++visits > MAX_VISITS) {
                return true;
            }
            if (Nodes.isInNestedScope(node, method)) {
                continue;
            }
            Expression write = null;
            if (node instanceof AssignExpr assignment) {
                write = Nodes.unwrap(assignment.getTarget());
            } else if (node instanceof UnaryExpr unary && step(unary)) {
                write = Nodes.unwrap(unary.getExpression());
            } else if (node instanceof MethodCallExpr nested) {
                if (setter(nested) && nested.getScope().map(ArgumentWrites::binding).orElse(null) == parameter) {
                    return true;
                }
                for (int arg = 0; arg < nested.getArguments().size(); arg++) {
                    if (binding(nested.getArgument(arg)) == parameter && modifies(target(nested), arg, depth - 1)) {
                        return true;
                    }
                }
            }
            if (write != null && !write.isNameExpr() && binding(write) == parameter) {
                return true;
            }
        }
        return false;
    }
}
