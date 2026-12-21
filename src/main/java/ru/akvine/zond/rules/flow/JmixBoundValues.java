package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.flow.JmixCallbackContracts.ControllerUses;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** В редакторе значение поля связано со свойством текущей сущности той же формы. */
public final class JmixBoundValues {
    private static final Set<String> REBINDING = Set.of("setValueSource", "setDataContainer", "setValueSourceProvider");

    private JmixBoundValues() {
    }

    public static boolean checked(JmixScreenDescriptors screen, XmlElement component, MethodCallExpr use,
                                  VariableDeclarator field) {
        String property = component.attribute("property");
        String container = screen.dataContainer(field.getNameAsString());
        if (property.isEmpty() || container.isEmpty() || screen.component(container, "instance").isEmpty()
                || !component.attribute("converter").isEmpty() || component.child("converter").isPresent()
                || !JmixComponentContracts.unchanged(field, REBINDING)
                || !(Nodes.enclosingCallable(use).orElse(null) instanceof MethodDeclaration method)
                || !method.isPrivate() || !method.getAnnotations().isEmpty() || Nodes.isInNestedScope(use, method)
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration editor)
                || editor.getExtendedTypes().stream().noneMatch(parent -> parent.getNameAsString().equals("StandardEditor"))
                || !container.equals(JmixComponentContracts.annotationValue(editor, "EditedEntityContainer", "value"))) {
            return false;
        }
        String suffix = Character.toUpperCase(property.charAt(0)) + property.substring(1);
        return !changed(method, suffix)
                && ControllerUses.of(method).allCallers(method, site -> knownBefore(site, suffix));
    }

    private static boolean changed(MethodDeclaration method, String suffix) {
        return JmixFieldAliases.changesValue(method) || method.findFirst(MethodCallExpr.class, call ->
                call.getNameAsString().equals("set" + suffix)
                        && call.getScope().filter(JmixBoundValues::editedEntity).isPresent()
                        || call.getNameAsString().equals("load") || call.getNameAsString().equals("setItem")).isPresent();
    }

    private static boolean knownBefore(MethodCallExpr site, String suffix) {
        if (site.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                || !(Nodes.enclosingCallable(site).orElse(null) instanceof MethodDeclaration caller)
                || caller.getBody().isEmpty() || Nodes.isInNestedScope(site, caller) || changed(caller, suffix)) {
            return false;
        }
        boolean read = false;
        for (Statement statement : caller.getBody().get().getStatements()) {
            if (statement.isAncestorOf(site)) {
                return read;
            }
            if (!statement.isExpressionStmt()) {
                return false;
            }
            if (statement.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr declaration
                    && declaration.getVariables().size() == 1
                    && declaration.getVariable(0).getInitializer()
                            .filter(initializer -> dereferences(initializer, "get" + suffix)).isPresent()) {
                read = true;
            }
        }
        return false;
    }

    private static boolean dereferences(Expression expression, String getterName) {
        Expression first = Nodes.unwrap(expression);
        while (first instanceof BinaryExpr binary) {
            first = Nodes.unwrap(binary.getLeft());
        }
        if (first.isUnaryExpr()) {
            first = Nodes.unwrap(first.asUnaryExpr().getExpression());
        }
        return first instanceof MethodCallExpr call
                && call.getScope().orElse(null) instanceof MethodCallExpr property
                && property.getNameAsString().equals(getterName) && property.getArguments().isEmpty()
                && property.getScope().filter(JmixBoundValues::editedEntity).isPresent();
    }

    private static boolean editedEntity(Expression scope) {
        return scope instanceof MethodCallExpr entity && entity.getNameAsString().equals("getEditedEntity")
                && entity.getArguments().isEmpty() && entity.getScope().filter(value -> !value.isThisExpr()).isEmpty();
    }
}
