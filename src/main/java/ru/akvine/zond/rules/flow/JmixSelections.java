package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

import static ru.akvine.zond.rules.flow.JmixComponentContracts.annotationValue;
import static ru.akvine.zond.rules.flow.JmixComponentContracts.injected;

/** Выбор строки сохраняется на синхронном пути до перезагрузки данных или изменения выделения. */
public final class JmixSelections {
    private static final int CALL_DEPTH = 4;
    private static final Set<String> CHANGES = Set.of("select", "deselect", "deselectAll", "setSelected",
            "setItems", "setSelectionMode", "setDataProvider", "setDataContainer");
    private static final Set<String> CONTAINER_CHANGES = Set.of("setItems", "setItem", "getMutableItems");

    private final JmixScreenDescriptors screen;
    private final VariableDeclarator field;
    private final XmlElement grid;
    private final String container;
    private final String loader;

    private JmixSelections(JmixScreenDescriptors screen, VariableDeclarator field, XmlElement grid) {
        this.screen = screen;
        this.field = field;
        this.grid = grid;
        this.container = grid.attribute("dataContainer");
        this.loader = screen.component(container, "collection").flatMap(element -> element.child("loader"))
                .map(element -> element.attribute("id")).orElse("");
    }

    public static boolean nonNull(JmixScreenDescriptors screen, MethodCallExpr call) {
        VariableDeclarator field = call.getScope().map(JmixComponentContracts::injected).orElse(null);
        if (field == null || !call.getArguments().isEmpty() || !JmixComponentContracts.unchanged(field, CHANGES)) {
            return false;
        }
        XmlElement grid = screen.component(field.getNameAsString(), "dataGrid").orElse(null);
        return grid != null && new JmixSelections(screen, field, grid).selectedAt(call, CALL_DEPTH);
    }

    private boolean selectedAt(MethodCallExpr use, int depth) {
        if (depth < 0 || !(Nodes.enclosingCallable(use).orElse(null) instanceof MethodDeclaration method)
                || Nodes.isInNestedScope(use, method) || changesData(method)) {
            return false;
        }
        if (removeAction(method) || enabledAction(method) || Guards.guardedByBranch(use, this::checked)
                || previousSetterDereferencesSelection(use)) {
            return true;
        }
        return method.isPrivate() && method.getAnnotations().isEmpty()
                && ControllerUses.of(method).allCallers(method, site -> localCall(site) && selectedAt(site, depth - 1));
    }

    private boolean changesData(MethodDeclaration method) {
        return method.findFirst(MethodCallExpr.class, call -> !Nodes.isInNestedScope(call, method)
                && (call.getNameAsString().equals("load") && receiver(call, loader)
                        || CONTAINER_CHANGES.contains(call.getNameAsString()) && receiver(call, container))).isPresent();
    }

    private boolean receiver(MethodCallExpr call, String id) {
        return !id.isEmpty() && call.getScope().map(JmixComponentContracts::injected)
                .filter(variable -> variable.getNameAsString().equals(id)).isPresent();
    }

    // RemoveAction наследует SecuredListAction.isApplicable(): при пустом выборе команда недоступна.
    private boolean removeAction(MethodDeclaration method) {
        if (method.getParameters().size() != 1
                || !LocalTypes.typeName(method.getParameter(0).getType()).equals("ActionPerformedEvent")
                || !ControllerUses.of(method).noDirectCalls(method)) {
            return false;
        }
        String id = annotationValue(method, "Subscribe", "value");
        return grid.child("actions").stream().flatMap(actions -> actions.children("action").stream())
                .anyMatch(action -> action.attribute("type").equals("remove") && !action.attribute("id").isBlank()
                        && id.equals(field.getNameAsString() + "." + action.attribute("id")));
    }

    private boolean enabledAction(MethodDeclaration handler) {
        return JmixEnabledRules.requiresSelection(handler, screen, grid, this::selectionTest)
                && handler.findFirst(MethodCallExpr.class, this::localCall).isEmpty();
    }

    private boolean checked(Expression test, boolean truth) {
        if (selectionTest(test, truth)) {
            return true;
        }
        if (!truth || !(test instanceof MethodCallExpr call) || !localCall(call) || !call.getArguments().isEmpty()) {
            return false;
        }
        MethodDeclaration predicate = call.findAncestor(TypeDeclaration.class)
                .flatMap(owner -> MethodCalls.findCallee(call, owner)).orElse(null);
        if (predicate == null || !predicate.isPrivate() || predicate.getBody().isEmpty() || changesData(predicate)) {
            return false;
        }
        BlockStmt body = predicate.getBody().get();
        if (body.getStatements().isEmpty() || !(body.getStatement(0) instanceof IfStmt guard)
                || !Guards.implies(guard.getCondition(), false, this::selectionTest)) {
            return false;
        }
        Statement reject = guard.getThenStmt();
        if (reject.isBlockStmt() && reject.asBlockStmt().getStatements().size() == 1) {
            reject = reject.asBlockStmt().getStatement(0);
        }
        return reject instanceof ReturnStmt result && result.getExpression()
                .filter(value -> value.isBooleanLiteralExpr() && !value.asBooleanLiteralExpr().getValue()).isPresent();
    }

    private boolean selectionTest(Expression test, boolean truth) {
        if (!truth && selectedSetCall(test, "isEmpty")) {
            return true;
        }
        if (!(test instanceof BinaryExpr binary)) {
            return false;
        }
        if (selectedSetCall(binary.getLeft(), "size") && binary.getRight().isIntegerLiteralExpr()) {
            String count = binary.getRight().asIntegerLiteralExpr().getValue();
            if (count.equals("0") || count.equals("1")) {
                return switch (binary.getOperator()) {
                    case EQUALS -> truth == count.equals("1");
                    case NOT_EQUALS -> truth == count.equals("0");
                    case GREATER -> truth;
                    case GREATER_EQUALS -> truth && count.equals("1");
                    case LESS -> !truth && count.equals("1");
                    case LESS_EQUALS -> !truth;
                    default -> false;
                };
            }
        }
        if (binary.getOperator() != (truth ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) {
            return false;
        }
        return binary.getRight().isNullLiteralExpr() && selection(binary.getLeft())
                || binary.getLeft().isNullLiteralExpr() && selection(binary.getRight());
    }

    private boolean selectedSetCall(Expression expression, String operation) {
        return expression instanceof MethodCallExpr call && call.getNameAsString().equals(operation)
                && call.getArguments().isEmpty() && call.getScope().orElse(null) instanceof MethodCallExpr selected
                && selected.getNameAsString().equals("getSelected") && selected.getArguments().isEmpty()
                && selected.getScope().map(JmixComponentContracts::injected).orElse(null) == field;
    }

    private boolean selection(Expression value) {
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("getSingleSelected")
                && call.getArguments().isEmpty() && call.getScope().map(JmixComponentContracts::injected).orElse(null) == field;
    }

    private boolean localCall(MethodCallExpr call) {
        return call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty();
    }

    private boolean previousSetterDereferencesSelection(MethodCallExpr call) {
        Statement statement = call.findAncestor(Statement.class).orElse(null);
        if (statement == null || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Node receiver = setterTarget(statement);
        if (receiver == null) {
            return false;
        }
        Statement previous = null;
        for (Statement current : block.getStatements()) {
            if (current == statement) {
                break;
            }
            previous = current;
        }
        if (previous == null || setterTarget(previous) != receiver) {
            return false;
        }
        Expression value = previous.asExpressionStmt().getExpression().asMethodCallExpr().getArgument(0);
        while (value instanceof MethodCallExpr getter && getter.getArguments().isEmpty()
                && getter.getNameAsString().startsWith("get") && getter.getScope().isPresent()) {
            value = getter.getScope().get();
            if (selection(value)) {
                return true;
            }
        }
        return false;
    }

    private Node setterTarget(Statement statement) {
        if (!statement.isExpressionStmt()
                || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                || call.getArguments().size() != 1 || !call.getNameAsString().startsWith("set")) {
            return null;
        }
        return call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
    }
}
