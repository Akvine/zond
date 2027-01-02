package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.flow.JmixComponentContracts.annotationValue;
import static ru.akvine.zond.rules.flow.JmixComponentContracts.injected;
import static ru.akvine.zond.rules.flow.JmixComponentContracts.unchanged;

/** Значение источника в событии и текущее значение поля имеют разные гарантии. */
public final class JmixFieldValues {
    private static final Set<String> INVALIDATIONS = Set.of("setNullOptionVisible", "clear", "setValueSource",
            "setOptions", "setOptionsList", "setOptionsMap");
    private static final Set<String> SHOW = Set.of("BeforeShowEvent", "AfterShowEvent");

    private JmixFieldValues() {
    }

    public static boolean nonNull(JmixScreenDescriptors screen, MethodCallExpr call) {
        if (!call.getArguments().isEmpty() || !(call.getScope().orElse(null) instanceof NameExpr name)) {
            return false;
        }
        if (LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter) {
            return checkBoxEvent(screen, parameter) || JmixValidatedFields.checked(call, parameter);
        }
        VariableDeclarator field = injected(name);
        if (field == null) {
            return false;
        }
        String id = field.getNameAsString();
        XmlElement choice = screen.component(id, "comboBox").or(() -> screen.component(id, "entityComboBox")).orElse(null);
        if (choice == null && screen.component(id, "textField").isEmpty()) {
            return false;
        }
        if (JmixFieldAliases.checked(call, field)) {
            return true;
        }
        if (choice != null && !choice.attribute("property").isEmpty()) {
            return JmixBoundValues.checked(screen, choice, call, field);
        }
        if (!unchanged(field, INVALIDATIONS) || (choice != null && !keepsSelection(choice, field))) {
            return false;
        }
        MethodDeclaration method = call.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null || lifecycle(method)) {
            return false;
        }
        List<MethodCallExpr> writes = ControllerUses.of(field).calls("setValue").stream()
                .filter(write -> write.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == field)
                .toList();
        if (writes.stream().noneMatch(write -> onShow(write) && initialized(write, choice))) {
            return false;
        }
        if (choice != null) {
            return writes.stream().allMatch(write -> initialized(write, choice)
                    || write.getArguments().size() == 1 && JmixChoiceDefaults.hasValue(write.getArgument(0), choice));
        }
        return writes.stream().allMatch(write -> textAssignment(write, id))
                && writes.stream().anyMatch(write -> onEmptyValue(write, id));
    }

    // В Jmix UI у обоих видов ComboBox есть отдельный обработчик Shift+Delete.
    // Скрытие пустого пункта списка не блокирует очистку доступного необязательного поля.
    private static boolean keepsSelection(XmlElement choice, VariableDeclarator field) {
        if (!choice.attribute("class").isEmpty() || !"false".equalsIgnoreCase(choice.attribute("nullOptionVisible"))) {
            return false;
        }
        boolean required = "true".equalsIgnoreCase(choice.attribute("required"))
                && unchanged(field, Set.of("setRequired"));
        boolean disabled = "false".equalsIgnoreCase(choice.attribute("enabled"))
                && unchanged(field, Set.of("setEnabled"));
        boolean readOnly = "false".equalsIgnoreCase(choice.attribute("editable"))
                && unchanged(field, Set.of("setEditable"));
        return required || disabled || readOnly;
    }

    private static boolean checkBoxEvent(JmixScreenDescriptors screen, Parameter parameter) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !LocalTypes.typeName(parameter.getType()).equals("ValueChangeEvent")
                || method.getParameters().size() != 1 || !ControllerUses.of(method).noDirectCalls(method)
                || method.findFirst(AssignExpr.class,
                        write -> LocalTypes.findDeclaration(write.getTarget()).orElse(null) == parameter).isPresent()) {
            return false;
        }
        String id = annotationValue(method, "Subscribe", "value");
        return !id.isBlank() && screen.component(id, "checkBox")
                .filter(box -> box.attribute("class").isEmpty()).isPresent();
    }

    private static boolean lifecycle(MethodDeclaration method) {
        if (method.getParameters().size() != 1 || !Annotations.has(method, "Subscribe")) {
            return false;
        }
        String type = LocalTypes.typeName(method.getParameter(0).getType());
        return type.equals("InitEvent") || type.equals("AfterInitEvent") || SHOW.contains(type);
    }

    private static boolean onShow(MethodCallExpr call) {
        if (!(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration method)
                || !lifecycle(method) || !SHOW.contains(LocalTypes.typeName(method.getParameter(0).getType()))
                || method.getBody().isEmpty()) {
            return false;
        }
        for (Statement statement : method.getBody().get().getStatements()) {
            if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() == call) {
                return true;
            }
            if (!statement.isExpressionStmt()) {
                return false;
            }
        }
        return false;
    }

    private static boolean initialized(MethodCallExpr write, XmlElement choice) {
        if (write.getArguments().size() != 1) {
            return false;
        }
        Expression value = write.getArgument(0);
        if (choice == null) {
            return literalText(value);
        }
        if (FlowAccessPaths.isEnumConstant(value) || value.isStringLiteralExpr()) {
            return true;
        }
        return value instanceof MethodCallExpr get && get.getNameAsString().equals("get")
                && get.getScope().orElse(null) instanceof MethodCallExpr items
                && items.getNameAsString().equals("getItems")
                && items.getScope().map(JmixComponentContracts::injected)
                        .filter(container -> container.getNameAsString().equals(choice.attribute("optionsContainer")))
                        .isPresent();
    }

    private static boolean textAssignment(MethodCallExpr write, String id) {
        if (write.getArguments().size() != 1) {
            return false;
        }
        Expression value = write.getArgument(0);
        if (literalText(value)) {
            return true;
        }
        MethodDeclaration method = write.findAncestor(MethodDeclaration.class).orElse(null);
        return method != null && annotationValue(method, "Subscribe", "value").equals(id)
                && eventValue(value, method) && write.findAncestor(IfStmt.class).isPresent();
    }

    private static boolean literalText(Expression value) {
        return value.isStringLiteralExpr() || value instanceof MethodCallExpr call
                && call.getNameAsString().equals("valueOf") && MethodCalls.isStaticCallOn(call, "java.lang.String");
    }

    private static boolean onEmptyValue(MethodCallExpr write, String id) {
        MethodDeclaration method = write.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null || !annotationValue(method, "Subscribe", "value").equals(id)
                || method.getBody().isEmpty() || method.getBody().get().getStatements().isEmpty()
                || !(method.getBody().get().getStatement(0) instanceof IfStmt check)
                || !(check.getCondition() instanceof BinaryExpr test) || test.getOperator() != BinaryExpr.Operator.EQUALS
                || !test.getRight().isNullLiteralExpr() || !eventValue(test.getLeft(), method)
                || !literalText(write.getArgument(0))) {
            return false;
        }
        Statement then = check.getThenStmt();
        if (then.isBlockStmt() && !then.asBlockStmt().getStatements().isEmpty()) {
            then = then.asBlockStmt().getStatement(0);
        }
        return then.isExpressionStmt() && then.asExpressionStmt().getExpression() == write;
    }

    private static boolean eventValue(Expression value, MethodDeclaration method) {
        return method.getParameters().size() == 1 && value instanceof MethodCallExpr event
                && event.getNameAsString().equals("getValue")
                && event.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == method.getParameter(0);
    }
}
