package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Динамическое обязательное поле в закрытом методе, вызванном после проверки ScreenValidation. */
public final class JmixValidatedFields {
    private static final Set<String> INVALIDATIONS = Set.of(
            "setVisible", "setEditable", "setEnabled", "setValidateOnCommit", "setValue", "clear", "setValueSource");

    private JmixValidatedFields() {
    }

    public static boolean checked(MethodCallExpr getter, Parameter input) {
        if (!(input.getParentNode().orElse(null) instanceof MethodDeclaration method) || !method.isPrivate()
                || !method.getAnnotations().isEmpty() || Nodes.isInNestedScope(getter, method)
                || method.findFirst(AssignExpr.class,
                        write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == input).isPresent()
                || modified(input) || nullHandlingBranch(getter, input)) {
            return false;
        }
        int index = method.getParameters().indexOf(input);
        return ControllerUses.of(method).allCallers(method, call ->
                LocalTypes.findDeclaration(call.getArgument(index)).orElse(null) instanceof VariableDeclarator field
                        && configured(field) && validatedBefore(call, field));
    }

    private static boolean nullHandlingBranch(MethodCallExpr getter, Parameter input) {
        for (Node node = getter; node != input.getParentNode().orElse(null) && node != null;
                node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt check && check.getThenStmt().isAncestorOf(getter)
                    && check.getCondition().findFirst(MethodCallExpr.class, call ->
                            call.getNameAsString().equals("getValue")
                                    && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == input)
                            .isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static boolean modified(Node field) {
        ControllerUses uses = ControllerUses.of(field);
        for (String mutation : INVALIDATIONS) {
            for (MethodCallExpr call : uses.calls(mutation)) {
                if (call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == field) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean configured(VariableDeclarator field) {
        if (!(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || !declaration.isPrivate() || declaration.isStatic() || field.getInitializer().isPresent()
                || !(declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> controller)
                || modified(field)) {
            return false;
        }
        List<AssignExpr> writes = controller.findAll(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field);
        if (writes.size() != 1 || !(writes.getFirst().getValue() instanceof MethodCallExpr)) {
            return false;
        }
        AssignExpr write = writes.getFirst();
        Statement statement = write.findAncestor(Statement.class).orElseThrow();
        if (!(statement.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(block.getParentNode().orElse(null) instanceof MethodDeclaration)) {
            return false;
        }
        List<MethodCallExpr> required = ControllerUses.of(field).calls("setRequired").stream()
                .filter(call -> call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == field).toList();
        if (required.size() != 1 || required.getFirst().getArguments().size() != 1
                || ConstantValues.condition(required.getFirst().getArgument(0)).filter(Boolean.TRUE::equals).isEmpty()) {
            return false;
        }
        Statement activation = required.getFirst().findAncestor(Statement.class).orElseThrow();
        if (activation.getParentNode().orElse(null) != block) {
            return false;
        }
        boolean assigned = false;
        for (Statement current : block.getStatements()) {
            if (current == activation) {
                return assigned;
            }
            if (current == statement) {
                assigned = true;
            } else if (assigned && !current.isExpressionStmt()) {
                return false;
            }
        }
        return false;
    }

    private static boolean validatedBefore(MethodCallExpr call, VariableDeclarator field) {
        if (!(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration method)
                || Nodes.isInNestedScope(call, method)) {
            return false;
        }
        return Guards.guardedByBranch(call, (condition, truth) -> truth && condition instanceof MethodCallExpr empty
                && empty.getNameAsString().equals("isEmpty") && empty.getArguments().isEmpty()
                && empty.getScope().orElse(null) instanceof NameExpr name
                && LocalTypes.stableLocal(name).flatMap(VariableDeclarator::getInitializer)
                        .filter(value -> validates(value, field)).isPresent()
                && untouchedErrors(method, name));
    }

    private static boolean untouchedErrors(MethodDeclaration method, NameExpr checked) {
        Node errors = LocalTypes.findDeclaration(checked).orElse(null);
        return errors != null && method.findFirst(NameExpr.class, name -> name != checked
                && name.getNameAsString().equals(checked.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == errors
                && name.getBegin().flatMap(at -> checked.getBegin().map(at::isBefore)).orElse(true)).isEmpty();
    }

    private static boolean validates(Expression value, VariableDeclarator field) {
        return value instanceof MethodCallExpr check && check.getNameAsString().equals("validateUiComponents")
                && check.getScope().filter(scope -> LibraryTypes.isType(scope, "io.jmix.ui.screen.ScreenValidation")).isPresent()
                && check.getArguments().size() == 1 && check.getArgument(0) instanceof MethodCallExpr collection
                && collection.getNameAsString().equals("of") && collection.getArguments().size() == 1
                && (MethodCalls.isStaticCallOn(collection, "java.util.Set")
                        || MethodCalls.isStaticCallOn(collection, "java.util.List"))
                && LocalTypes.findDeclaration(collection.getArgument(0)).orElse(null) == field;
    }
}
