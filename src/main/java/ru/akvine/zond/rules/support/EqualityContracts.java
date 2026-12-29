package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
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
        return method.findFirst(InstanceOfExpr.class, test -> LocalTypes.typeName(test.getType())
                .equals(type.getNameAsString()) && !Nodes.isInNestedScope(test, method)).isPresent()
                && new EqualityGuards(method, type, EqualityGuards.Guard.OWN_TYPE).required();
    }

    public static boolean strictClass(MethodDeclaration method, ClassOrInterfaceDeclaration type) {
        return method.findFirst(MethodCallExpr.class, EqualityGuards::getClassCall).isPresent()
                && new EqualityGuards(method, type, EqualityGuards.Guard.SAME_CLASS).required();
    }

    public static boolean overridesCanEqual(ClassOrInterfaceDeclaration child) {
        return child.getMethodsByName("canEqual").stream().anyMatch(method -> objectPredicate(method)
                && new EqualityGuards(method, child, EqualityGuards.Guard.CAN_EQUAL).required());
    }

    public static boolean checksCanEqual(ClassOrInterfaceDeclaration parent, ClassOrInterfaceDeclaration child,
                                         boolean generatedChild) {
        boolean overridable = parent.getMethodsByName("canEqual").stream().anyMatch(method ->
                objectPredicate(method) && !method.isFinal() && (method.isPublic() || method.isProtected()));
        boolean implicit = generatedChild && child.getMethodsByName("canEqual").stream()
                .noneMatch(method -> method.getParameters().size() == 1);
        if (!overridable || !implicit && !overridesCanEqual(child)) {
            return false;
        }
        return objectEquals(parent).filter(method ->
                new EqualityGuards(method, parent, EqualityGuards.Guard.RECIPROCAL).required()).isPresent();
    }
}
