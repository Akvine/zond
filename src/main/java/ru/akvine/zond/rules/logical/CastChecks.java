package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Доказательство типа должно относиться к той же версии значения и нужной ветви. */
public final class CastChecks {
    private static final Set<String> CLASS_METHODS = Set.of("getClass", "getUserClass");
    private static final int MAX_DELEGATIONS = 3;

    private CastChecks() {
    }

    public static boolean checked(CastExpr cast, ProjectClasses classes) {
        NameExpr use = Nodes.unwrap(cast.getExpression()).asNameExpr();
        return Guards.isProven(cast, (test, truth) -> proves(test, truth, use, cast.getType())
                        || truth && test instanceof InstanceOfExpr check && sameValue(check.getExpression(), use)
                        && commonBase(check.getType(), cast.getType(), classes),
                call -> validated(call, use, cast.getType(), classes, MAX_DELEGATIONS));
    }

    private static boolean commonBase(Type checked, Type target, ProjectClasses classes) {
        ClassOrInterfaceDeclaration marker = checked.toClassOrInterfaceType().flatMap(classes::resolve).orElse(null);
        if (marker == null || marker.isPublic() || !marker.isInterface() || !marker.isNestedType()) {
            return false;
        }
        List<ClassOrInterfaceDeclaration> implementations = classes.all().stream()
                .filter(type -> ProjectDeclarations.of(type).ancestors(type).stream().anyMatch(parent -> parent == marker))
                .toList();
        if (implementations.isEmpty()) {
            return false;
        }
        for (ClassOrInterfaceDeclaration type : implementations) {
            if (!type.isFinal() || type.getParentNode().orElse(null) != marker.getParentNode().orElse(null)
                    || type.getExtendedTypes().stream().noneMatch(parent -> matches(parent, target)
                    || Types.isKindOf(parent, Set.of(LocalTypes.typeName(target))).orElse(false))) {
                return false;
            }
        }
        return true;
    }

    public static boolean proves(Expression condition, boolean truth, NameExpr use, Type target) {
        if (condition instanceof InstanceOfExpr test) {
            return truth && sameValue(test.getExpression(), use) && matches(test.getType(), target);
        }
        if (condition instanceof BinaryExpr binary) {
            if (binary.getOperator() != (truth ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)) {
                return false;
            }
            Expression left = Nodes.unwrap(binary.getLeft());
            Expression right = Nodes.unwrap(binary.getRight());
            // Приведение null к ссылочному типу само по себе безопасно.
            return left.isNullLiteralExpr() && sameValue(right, use)
                    || right.isNullLiteralExpr() && sameValue(left, use)
                    || comparison(left, right, use, target);
        }
        if (!truth || !(condition instanceof MethodCallExpr call) || call.getArguments().size() != 1
                || call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = call.getScope().get();
        Expression input = call.getArgument(0);
        return switch (call.getNameAsString()) {
            case "isInstance" -> scope instanceof ClassExpr literal && matches(literal.getType(), target)
                    && sameValue(input, use);
            case "isAssignableFrom" -> scope instanceof ClassExpr literal && matches(literal.getType(), target)
                    && classOf(input, use);
            case "equals" -> scope.isSuperExpr() && sameValue(input, use) && ownerType(use, target)
                    || comparison(scope, input, use, target);
            default -> false;
        };
    }

    private static boolean comparison(Expression left, Expression right, NameExpr use, Type target) {
        if (left instanceof ClassExpr literal) {
            return matches(literal.getType(), target) && (classOf(right, use) || typeParameter(right, use));
        }
        if (right instanceof ClassExpr literal) {
            return matches(literal.getType(), target) && (classOf(left, use) || typeParameter(left, use));
        }
        return ownerType(use, target) && (classOf(left, use) && ownClass(right) || classOf(right, use) && ownClass(left));
    }

    private static boolean typeParameter(Expression expression, NameExpr use) {
        return LocalTypes.findDeclaration(expression).orElse(null) instanceof Parameter type
                && LocalTypes.typeName(type.getType()).equals("Class")
                && LocalTypes.findDeclaration(use).orElse(null) instanceof Parameter value
                && value.getParentNode().orElse(null) == type.getParentNode().orElse(null)
                && !ConstantValues.isReassigned(value) && !ConstantValues.isReassigned(type);
    }

    private static boolean ownerType(NameExpr use, Type target) {
        return use.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> LocalTypes.typeName(target).equals(type.getNameAsString())).isPresent();
    }

    private static boolean classOf(Expression expression, NameExpr use) {
        if (!(expression instanceof MethodCallExpr call) || !CLASS_METHODS.contains(call.getNameAsString())) {
            return false;
        }
        return call.getArguments().isEmpty() && call.getScope().filter(scope -> sameValue(scope, use)).isPresent()
                || call.getArguments().size() == 1 && sameValue(call.getArgument(0), use);
    }

    private static boolean ownClass(Expression expression) {
        return expression instanceof MethodCallExpr call && CLASS_METHODS.contains(call.getNameAsString())
                && (call.getArguments().isEmpty() && call.getScope().map(Expression::isThisExpr).orElse(true)
                || call.getArguments().size() == 1 && call.getArgument(0).isThisExpr());
    }

    private static boolean sameValue(Expression expression, NameExpr use) {
        if (!(Nodes.unwrap(expression) instanceof NameExpr name)) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        return declared != null && LocalTypes.findDeclaration(use).orElse(null) == declared
                && (!ConstantValues.isReassigned(declared) || AssertedValues.sameValue(name, use));
    }

    public static boolean matches(Type checked, Type target) {
        String actual = checked.isPrimitiveType()
                ? checked.asPrimitiveType().toBoxedType().getNameAsString() : LocalTypes.typeName(checked);
        if (!actual.equals(LocalTypes.typeName(target)) || checked.isArrayType() != target.isArrayType()) {
            return false;
        }
        String written = checked.toClassOrInterfaceType().map(type -> type.getNameWithScope()).orElse(actual);
        String expected = target.toClassOrInterfaceType().map(type -> type.getNameWithScope()).orElse(actual);
        return !written.contains(".") || !expected.contains(".") || written.equals(expected);
    }

    private static boolean validated(MethodCallExpr call, NameExpr use, Type target, ProjectClasses classes, int depth) {
        ClassOrInterfaceDeclaration owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null || depth == 0 || call.getArguments().size() != 1 || !sameValue(call.getArgument(0), use)
                || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()) {
            return false;
        }
        MethodDeclaration method = MethodCalls.findCallee(call, owner).orElse(null);
        return validator(method, owner, target, classes, depth);
    }

    private static boolean validator(MethodDeclaration method, ClassOrInterfaceDeclaration owner, Type target,
                                     ProjectClasses classes, int depth) {
        if (method == null || method.getParameters().size() != 1 || method.getBody().isEmpty()
                || !method.getType().isVoidType() || method.getBody().get().getStatements().size() != 1) {
            return false;
        }
        if (!method.isPrivate() && !method.isStatic() && !method.isFinal() && classes.subclasses(owner).stream()
                .anyMatch(child -> !child.getMethodsByName(method.getNameAsString()).isEmpty())) {
            return false;
        }
        Parameter value = method.getParameter(0);
        Statement statement = method.getBody().get().getStatement(0);
        if (statement instanceof IfStmt guard && throwsDirectly(guard.getThenStmt())) {
            return Guards.implies(guard.getCondition(), false, (test, truth) ->
                    rejectsMismatch(test, truth, value, target));
        }
        if (depth == 0 || !statement.isExpressionStmt()
                || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr delegate)
                || delegate.getArguments().size() != 1 || delegate.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                || !(delegate.getArgument(0) instanceof MethodCallExpr actual)
                || !actual.getNameAsString().equals("getClass") || !actual.getArguments().isEmpty()
                || actual.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != value) {
            return false;
        }
        List<MethodDeclaration> overloads = owner.getMethodsByName(delegate.getNameAsString()).stream()
                .filter(candidate -> candidate.getParameters().size() == 1
                        && LocalTypes.typeName(candidate.getParameter(0).getType()).equals("Class")).toList();
        return overloads.size() == 1 && validator(overloads.getFirst(), owner, target, classes, depth - 1);
    }

    private static boolean rejectsMismatch(Expression test, boolean truth, Parameter parameter, Type target) {
        if (!truth) {
            return false;
        }
        if (test instanceof InstanceOfExpr type) {
            return matches(type.getType(), target) && LocalTypes.findDeclaration(type.getExpression()).orElse(null) == parameter;
        }
        if (!(test instanceof MethodCallExpr check) || check.getArguments().size() != 1
                || !(check.getScope().orElse(null) instanceof ClassExpr literal) || !matches(literal.getType(), target)) {
            return false;
        }
        Expression argument = check.getArgument(0);
        if (check.getNameAsString().equals("isInstance")) {
            return LocalTypes.findDeclaration(argument).orElse(null) == parameter;
        }
        if (!check.getNameAsString().equals("isAssignableFrom")) {
            return false;
        }
        if (argument instanceof MethodCallExpr actual && actual.getNameAsString().equals("getClass")
                && actual.getArguments().isEmpty()) {
            return actual.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == parameter;
        }
        return LocalTypes.typeName(parameter.getType()).equals("Class")
                && LocalTypes.findDeclaration(argument).orElse(null) == parameter;
    }

    private static boolean throwsDirectly(Statement statement) {
        return statement.isThrowStmt() || statement.isBlockStmt()
                && statement.asBlockStmt().getStatements().size() == 1 && statement.asBlockStmt().getStatement(0).isThrowStmt();
    }
}
