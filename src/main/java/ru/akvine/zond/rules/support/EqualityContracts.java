package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.Optional;

/** Отделяет реализацию Object.equals от одноимённых перегрузок и учитывает взаимную проверку canEqual. */
public final class EqualityContracts {
    private EqualityContracts() {
    }

    public static Optional<MethodDeclaration> objectEquals(ClassOrInterfaceDeclaration type) {
        return type.getMethodsByName("equals").stream()
                .filter(EqualityContracts::objectPredicate)
                .filter(MethodDeclaration::isPublic)
                .findFirst();
    }

    /** Lombok отказывается создавать пару при наличии equals с одним параметром или hashCode без параметров. */
    public static boolean blocksGeneration(ClassOrInterfaceDeclaration type) {
        for (MethodDeclaration method : type.getMethods()) {
            if (Annotations.has(method, "Tolerate")) {
                continue;
            }
            int arity = method.getParameters().size();
            if (method.getNameAsString().equals("hashCode") && arity == 0
                    || method.getNameAsString().equals("equals") && arity == 1) {
                return true;
            }
        }
        return false;
    }

    private static boolean objectPredicate(MethodDeclaration method) {
        if (method.isStatic() || method.isPrivate() || method.getParameters().size() != 1
                || method.getBody().isEmpty() || !method.getType().asString().equals("boolean")
                || method.getParameter(0).isVarArgs()
                || !(method.getParameter(0).getType() instanceof ClassOrInterfaceType type)) {
            return false;
        }
        return LibraryTypes.isType(type, "java.lang.Object");
    }

    public static boolean testsOwnType(MethodDeclaration method, ClassOrInterfaceDeclaration type) {
        return method.findFirst(InstanceOfExpr.class, test -> testsArgument(test, method, type)
                && !Nodes.isInNestedScope(test, method)).isPresent();
    }

    public static boolean overridesCanEqual(ClassOrInterfaceDeclaration child) {
        return child.getMethodsByName("canEqual").stream().anyMatch(method -> rejectsBase(method, child));
    }

    public static boolean checksCanEqual(ClassOrInterfaceDeclaration parent, ClassOrInterfaceDeclaration child) {
        if (!parent.getMethodsByName("canEqual").stream().anyMatch(method ->
                objectPredicate(method) && !method.isFinal() && (method.isPublic() || method.isProtected()))
                || !overridesCanEqual(child)) {
            return false;
        }
        return objectEquals(parent).filter(method -> requiresReciprocity(method, parent)).isPresent();
    }

    private static boolean rejectsBase(MethodDeclaration method, ClassOrInterfaceDeclaration child) {
        if (!objectPredicate(method) || method.getBody().orElseThrow().getStatements().size() != 1
                || !(method.getBody().orElseThrow().getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        return result.getExpression().map(Nodes::unwrap).filter(InstanceOfExpr.class::isInstance)
                .map(InstanceOfExpr.class::cast).filter(test -> testsArgument(test, method, child)).isPresent();
    }

    private static boolean requiresReciprocity(MethodDeclaration equals, ClassOrInterfaceDeclaration owner) {
        for (InstanceOfExpr test : equals.findAll(InstanceOfExpr.class)) {
            if (!(test.getPattern().orElse(null) instanceof TypePatternExpr binding)
                    || !testsArgument(test, equals, owner) || Nodes.isInNestedScope(test, equals)) {
                continue;
            }
            Optional<ReturnStmt> result = test.findAncestor(ReturnStmt.class);
            if (result.isPresent() && result.get().getExpression()
                    .filter(expression -> requiresCall(expression, binding.getNameAsString())).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static boolean testsArgument(InstanceOfExpr test, MethodDeclaration method,
                                         ClassOrInterfaceDeclaration type) {
        return test.getExpression() instanceof NameExpr name
                && name.getNameAsString().equals(method.getParameter(0).getNameAsString())
                && LocalTypes.typeName(test.getType()).equals(type.getNameAsString());
    }

    private static boolean requiresCall(Expression expression, String other) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.AND) {
            return requiresCall(binary.getLeft(), other) || requiresCall(binary.getRight(), other);
        }
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("canEqual")
                && call.getScope().orElse(null) instanceof NameExpr receiver && receiver.getNameAsString().equals(other)
                && call.getArguments().size() == 1 && call.getArgument(0).isThisExpr();
    }
}
