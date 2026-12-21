package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

import static ru.akvine.zond.rules.flow.JmixComponentContracts.injected;
import static ru.akvine.zond.rules.flow.JmixComponentContracts.string;

/** Связывает проверенный аргумент с компонентом с учётом значения второго параметра в данной ветке. */
public final class JmixFieldAliases {
    private static final Set<String> WRITES = Set.of("clear", "setValue", "setValueSource", "setOptionsMap",
            "setOptionsList", "setOptions", "setItems", "setEditedEntity", "setEntityToEdit");

    private JmixFieldAliases() {
    }

    public static boolean checked(MethodCallExpr getter, VariableDeclarator field) {
        if (!(Nodes.enclosingCallable(getter).orElse(null) instanceof MethodDeclaration method) || !method.isPrivate()
                || !method.getAnnotations().isEmpty() || Nodes.isInNestedScope(getter, method)
                || method.getParameters().isEmpty() || changesValue(method)) {
            return false;
        }
        return Guards.guardedByBranch(getter, (test, truth) -> {
            if (!(test instanceof BinaryExpr comparison)
                    || comparison.getOperator() != (truth ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) {
                return false;
            }
            Expression side = comparison.getRight().isNullLiteralExpr() ? comparison.getLeft()
                    : comparison.getLeft().isNullLiteralExpr() ? comparison.getRight() : null;
            if (!(side instanceof MethodCallExpr call) || !call.getNameAsString().equals("getValue")
                    || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
                return false;
            }
            int position = position(method, call.getScope().get());
            return position >= 0 && ControllerUses.of(method).allCallers(method, site ->
                    injected(site.getArgument(position)) == field
                            || Guards.guardedByBranch(getter,
                            (condition, taken) -> excluded(method, site, condition, taken)));
        });
    }

    public static boolean changesValue(MethodDeclaration method) {
        return method.findFirst(MethodCallExpr.class, call -> WRITES.contains(call.getNameAsString())).isPresent();
    }

    private static boolean excluded(MethodDeclaration method, MethodCallExpr site, Expression test, boolean truth) {
        if (!(test instanceof MethodCallExpr equals) || !equals.getNameAsString().equals("equals")
                || equals.getArguments().size() != 1 || equals.getScope().isEmpty()) {
            return false;
        }
        int index = position(method, equals.getScope().get());
        if (index < 0 || !LocalTypes.typeName(method.getParameter(index).getType()).equals("String")) {
            return false;
        }
        String expected = string(equals.getArgument(0));
        String actual = string(site.getArgument(index));
        return !expected.isEmpty() && !actual.isEmpty() && expected.equals(actual) != truth;
    }

    private static int position(MethodDeclaration method, Expression expression) {
        Node node = LocalTypes.findDeclaration(expression).orElse(null);
        if (!(node instanceof Parameter parameter) || parameter.getParentNode().orElse(null) != method
                || method.findFirst(AssignExpr.class,
                        write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == parameter).isPresent()) {
            return -1;
        }
        return method.getParameters().indexOf(parameter);
    }
}
