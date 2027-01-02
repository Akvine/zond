package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.Optional;

/** Вызов функционального интерфейса JDK может вести в тело метода проекта. */
public final class FunctionalDispatch {
    private FunctionalDispatch() {
    }

    public record Contract(String qualifiedName, String method, int arity) {
        public static Contract function(String name, String method, int arity) {
            return new Contract("java.util.function." + name, method, arity);
        }
    }

    public static MethodDeclaration invocation(MethodCallExpr site, ProjectClasses classes) {
        Expression receiver = site.getScope().orElse(null);
        return receiver == null ? null : implementation(Nodes.unwrap(receiver), site.getNameAsString(),
                site.getArguments().size(), classes);
    }

    public static MethodDeclaration reference(MethodReferenceExpr site, ProjectClasses classes) {
        return implementation(Nodes.unwrap(site.getScope()), site.getIdentifier(), -1, classes);
    }

    private static MethodDeclaration implementation(Expression scope, String name, int arity, ProjectClasses classes) {
        if (!supported(name, arity)) {
            return null;
        }
        Type type = writtenType(scope).orElse(null);
        if (!(type instanceof ClassOrInterfaceType declared)) {
            return null;
        }
        Contract contract = contract(declared.getNameAsString());
        if (contract == null || !contract.method().equals(name) || arity >= 0 && contract.arity() != arity
                || !LibraryTypes.isType(declared, contract.qualifiedName())) {
            return null;
        }
        TypeDeclaration<?> concrete = ReceiverBinding.resolve(scope, classes);
        if (!(concrete instanceof ClassOrInterfaceDeclaration actual) || actual.isInterface()) {
            return null;
        }
        for (ClassOrInterfaceType parent : actual.getImplementedTypes()) {
            if (LibraryTypes.isType(parent, contract.qualifiedName())) {
                return choose(actual, parent, contract);
            }
        }
        return null;
    }

    private static Optional<Type> writtenType(Expression scope) {
        if (scope.isTypeExpr() && scope.getParentNode().orElse(null) instanceof MethodReferenceExpr reference) {
            return LocalTypes.findDeclaration(reference, MethodReferences.receiverName(reference))
                    .flatMap(LibraryTypes::declarationType);
        }
        if (scope.isCastExpr()) {
            return Optional.of(scope.asCastExpr().getType());
        }
        if (scope instanceof MethodCallExpr call) {
            return Optional.ofNullable(CallFrame.declared(call)).map(MethodDeclaration::getType);
        }
        return LibraryTypes.declared(scope);
    }

    private static MethodDeclaration choose(ClassOrInterfaceDeclaration owner, ClassOrInterfaceType parent,
                                             Contract contract) {
        MethodDeclaration selected = null;
        for (MethodDeclaration candidate : DeclaredMembers.of(owner).methods(contract.method())) {
            if (!candidate.isPublic() || candidate.isStatic() || candidate.getBody().isEmpty()
                    || candidate.getParameters().size() != contract.arity() || !compatible(candidate, parent)) {
                continue;
            }
            if (selected != null) {
                return null;
            }
            selected = candidate;
        }
        return selected;
    }

    // Consumer<Long>.accept(Long) и соседняя перегрузка accept(String) имеют одинаковую арность.
    private static boolean compatible(MethodDeclaration method, ClassOrInterfaceType contract) {
        for (int i = 0; i < method.getParameters().size(); i++) {
            int argument = contract.getNameAsString().equals("BinaryOperator") ? 0 : i;
            Type expected = LibraryTypes.argument(contract, argument).orElse(null);
            Type actual = method.getParameter(i).getType();
            if (method.getParameter(i).isVarArgs() || expected == null && !LibraryTypes.isType(actual, "java.lang.Object")) {
                return false;
            }
            if (expected != null && !sameType(expected, actual)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameType(Type expected, Type actual) {
        if (expected.getArrayLevel() != actual.getArrayLevel()
                || !LocalTypes.typeName(expected).equals(LocalTypes.typeName(actual))) {
            return false;
        }
        if (expected.getElementType() instanceof ClassOrInterfaceType left
                && actual.getElementType() instanceof ClassOrInterfaceType right) {
            Optional<String> first = MethodSignatures.qualifiedName(left);
            Optional<String> second = MethodSignatures.qualifiedName(right);
            return first.isEmpty() || second.isEmpty() || first.equals(second);
        }
        return true;
    }

    private static boolean supported(String name, int arity) {
        return switch (name) {
            case "run", "get", "call" -> arity <= 0;
            case "test", "apply", "accept" -> arity < 0 || arity == 1 || arity == 2;
            default -> false;
        };
    }

    private static Contract contract(String name) {
        return switch (name) {
            case "Runnable" -> new Contract("java.lang.Runnable", "run", 0);
            case "Callable" -> new Contract("java.util.concurrent.Callable", "call", 0);
            case "Supplier" -> Contract.function(name, "get", 0);
            case "Consumer" -> Contract.function(name, "accept", 1);
            case "Predicate" -> Contract.function(name, "test", 1);
            case "Function", "UnaryOperator" -> Contract.function(name, "apply", 1);
            case "BiConsumer" -> Contract.function(name, "accept", 2);
            case "BiPredicate" -> Contract.function(name, "test", 2);
            case "BiFunction", "BinaryOperator" -> Contract.function(name, "apply", 2);
            default -> null;
        };
    }
}
