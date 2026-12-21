package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.Set;
import java.util.function.Predicate;

/** Отрицательное условие для конкретного вызова. Незаполненное ссылочное поле нового DTO равно null. */
public final class FreshArgumentGuards {
    private static final Set<String> PRECONDITIONS = Set.of("isNotNull", "notNull", "requireNonNull");

    private FreshArgumentGuards() {
    }

    public static Predicate<Node> excluded(MethodCallExpr call, MethodDeclaration target, ProjectClasses classes) {
        if (call.getArguments().size() != target.getParameters().size() || call.getArguments().isEmpty()) {
            return node -> false;
        }
        return node -> Nodes.enclosingCallable(node).orElse(null) == target
                && Guards.guardedByBranch(node, (test, truth) -> impossible(call, target, classes, test, truth));
    }

    private static boolean impossible(MethodCallExpr call, MethodDeclaration target, ProjectClasses classes,
                                      Expression test, boolean truth) {
        if (!(test instanceof BinaryExpr comparison)
                || comparison.getOperator() != (truth ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)
                || !(comparison.getLeft().isNullLiteralExpr() || comparison.getRight().isNullLiteralExpr())) {
            return false;
        }
        Expression read = comparison.getLeft().isNullLiteralExpr() ? comparison.getRight() : comparison.getLeft();
        if (!(read instanceof MethodCallExpr getter) || !getter.getArguments().isEmpty()
                || getter.getNameAsString().length() < 4 || !getter.getNameAsString().startsWith("get")
                || !(getter.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof Parameter parameter)) {
            return false;
        }
        for (int i = 0; i < target.getParameters().size(); i++) {
            if (target.getParameter(i) == parameter) {
                String suffix = getter.getNameAsString().substring(3);
                String property = Character.toLowerCase(suffix.charAt(0)) + suffix.substring(1);
                return unset(call.getArgument(i), parameter, getter, classes, property);
            }
        }
        return false;
    }

    private static boolean unset(Expression argument, Parameter parameter, MethodCallExpr getter,
                                 ProjectClasses classes, String property) {
        VariableDeclarator local = LocalTypes.stableLocal(argument).orElse(null);
        Expression creation = local == null ? argument : local.getInitializer().orElse(null);
        if (local != null && Nodes.enclosingCallable(argument).filter(body -> body.findFirst(NameExpr.class,
                ref -> ref != argument && ref.getNameAsString().equals(local.getNameAsString())
                        && LocalTypes.findDeclaration(ref).orElse(null) == local).isEmpty()).isEmpty()) {
            return false;
        }
        if (local != null && Loops.enclosingIteration(argument).filter(loop -> !Nodes.isInside(local, loop)).isPresent()) {
            return false;
        }
        if (!parameter.getType().isClassOrInterfaceType()) {
            return false;
        }
        ClassOrInterfaceDeclaration type = classes.resolve(parameter.getType().asClassOrInterfaceType()).orElse(null);
        if (type == null || !type.getExtendedTypes().isEmpty() || !type.getConstructors().isEmpty()
                || type.getMembers().stream().anyMatch(member -> member.isInitializerDeclaration())
                || !uninitialized(type, property) || !DirectProperties.directGetter(type, property, getter.getNameAsString())) {
            return false;
        }
        while (creation instanceof MethodCallExpr setter) {
            String name = setter.getNameAsString();
            if (setter.getArguments().size() != 1 || !name.startsWith("set") || name.length() < 4
                    || !type.getMethodsByName(name).isEmpty()) {
                return false;
            }
            String written = Character.toLowerCase(name.charAt(3)) + name.substring(4);
            if (property.equals(written) || !DirectProperties.simpleAccessors(type, written)) {
                return false;
            }
            creation = setter.getScope().orElse(null);
        }
        return creation instanceof ObjectCreationExpr object && object.getArguments().isEmpty()
                && object.getAnonymousClassBody().isEmpty() && classes.resolve(object.getType()).orElse(null) == type
                && readOnlyBefore(parameter, getter, type);
    }

    private static boolean uninitialized(ClassOrInterfaceDeclaration type, String property) {
        FieldDeclaration field = type.getFieldByName(property).orElse(null);
        return field != null && !field.isStatic() && field.getVariables().stream().anyMatch(variable ->
                variable.getNameAsString().equals(property) && !variable.getType().isPrimitiveType()
                        && variable.getInitializer().isEmpty());
    }

    private static boolean readOnlyBefore(Parameter parameter, MethodCallExpr getter, ClassOrInterfaceDeclaration type) {
        if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration target) || getter.getBegin().isEmpty()) {
            return false;
        }
        boolean repeated = Loops.enclosingIteration(getter).isPresent();
        for (NameExpr use : target.findAll(NameExpr.class, name -> parameter.getNameAsString().equals(name.getNameAsString()))) {
            if (!repeated && use.getBegin().filter(at -> at.isAfter(getter.getBegin().get())).isPresent()) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
                return false;
            }
            String name = call.getNameAsString();
            if (call.getScope().orElse(null) == use && name.startsWith("get") && name.length() > 3
                    && call.getArguments().isEmpty() && DirectProperties.directGetter(type,
                    Character.toLowerCase(name.charAt(3)) + name.substring(4), name)) {
                continue;
            }
            if (!PRECONDITIONS.contains(name) || call.getArguments().size() != 1 || call.getArgument(0) != use
                    || call.getScope().map(Object::toString).filter(Set.of("Objects", "Assert", "Asserts")::contains).isEmpty()) {
                return false;
            }
        }
        return true;
    }
}
