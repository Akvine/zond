package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Контракт принадлежит конкретному объявлению. При неоднозначной перегрузке требуется согласие всех целей. */
public final class ReturnContracts {
    public static final String CHECK = "CheckReturnValue";
    public static final String IGNORE = "CanIgnoreReturnValue";
    private static final Map<String, String> VOID_TARGETS = Map.of(
            "Runnable", "java.lang.Runnable",
            "Consumer", "java.util.function.Consumer",
            "BiConsumer", "java.util.function.BiConsumer",
            "IntConsumer", "java.util.function.IntConsumer",
            "LongConsumer", "java.util.function.LongConsumer",
            "DoubleConsumer", "java.util.function.DoubleConsumer");

    private ReturnContracts() {
    }

    public static boolean conflict(Set<String> names) {
        return names.contains(CHECK) && names.contains(IGNORE);
    }

    public static boolean checked(TypeDeclaration<?> owner) {
        Set<String> names = TestClasses.annotationNames(owner);
        return names.contains(CHECK) && !names.contains(IGNORE);
    }

    public static boolean noResult(MethodDeclaration method) {
        Type type = method.getType();
        return type.isVoidType() || LibraryTypes.isType(type, "java.lang.Void");
    }

    public static boolean requiresResult(CallableDeclaration<?> declaration) {
        if (declaration instanceof MethodDeclaration method && noResult(method)) {
            return false;
        }
        Set<String> names = TestClasses.annotationNames(declaration);
        if (names.contains(IGNORE)) {
            return false;
        }
        return names.contains(CHECK)
                || declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner && checked(owner);
    }

    public static Optional<TypeDeclaration<?>> constructedType(ObjectCreationExpr creation) {
        ProjectDeclarations declarations = ProjectDeclarations.of(creation);
        String name = creation.getType().getNameWithScope();
        if (creation.getScope().isPresent()) {
            Expression scope = creation.getScope().get();
            Optional<TypeDeclaration<?>> outer = Types.projectType(scope)
                    .or(() -> LocalTypes.typeOf(scope).flatMap(type -> declarations.find(type, scope)));
            if (outer.isPresent()) {
                for (Node member : outer.get().getMembers()) {
                    if (member instanceof TypeDeclaration<?> inner && inner.getNameAsString().equals(name)) {
                        return Optional.of(inner);
                    }
                }
                return Optional.empty();
            }
        }
        return Types.resolve(creation.getType()).flatMap(Types::projectType)
                .or(() -> declarations.find(name, creation));
    }

    public static boolean requiresResult(ObjectCreationExpr creation) {
        TypeDeclaration<?> owner = constructedType(creation).orElse(null);
        // new Interface() {} вызывает конструктор Object, у интерфейса нет конструктора.
        if (owner == null || owner instanceof ClassOrInterfaceDeclaration type && type.isInterface()) {
            return false;
        }
        if (owner.getConstructors().isEmpty()) {
            return checked(owner);
        }
        int count = creation.getArguments().size();
        List<ConstructorDeclaration> targets = owner.getConstructors().stream()
                .filter(constructor -> accepts(constructor, count)).toList();
        return !targets.isEmpty() && targets.stream().allMatch(ReturnContracts::requiresResult);
    }

    public static boolean accepts(CallableDeclaration<?> declaration, int count) {
        int arity = declaration.getParameters().size();
        if (arity > 0 && declaration.getParameter(arity - 1).isVarArgs()) {
            return count >= arity - 1;
        }
        return count == arity;
    }

    public static boolean discardsResult(Expression expression) {
        Node node = expression;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            node = parent;
        }
        Node parent = node.getParentNode().orElse(null);
        Type type;
        if (parent instanceof VariableDeclarator variable) {
            type = variable.getType();
        } else if (parent instanceof CastExpr cast) {
            type = cast.getType();
        } else {
            return false;
        }
        String target = VOID_TARGETS.get(LocalTypes.typeName(type));
        return target != null && LibraryTypes.isType(type, target);
    }

    // Инициализаторы полей не имеют вызывающего метода, поэтому могут отсутствовать в графе вызовов.
    public static boolean checkedCall(MethodCallExpr call, CallGraph graph) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (!targets.isEmpty()) {
            return targets.stream().allMatch(ReturnContracts::requiresResult);
        }
        Optional<MethodDeclaration> declaration = Types.declaration(call);
        if (declaration.isPresent()) {
            return requiresResult(declaration.get());
        }
        if (call.getScope().isPresent() && !call.getScope().get().isThisExpr()) {
            return false;
        }
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        return owner != null && MethodCalls.findCallee(call, owner.getMethodsByName(call.getNameAsString()))
                .filter(ReturnContracts::requiresResult).isPresent();
    }

    public static boolean discardedReference(MethodReferenceExpr reference) {
        if (!discardsResult(reference)) {
            return false;
        }
        Expression scope = reference.getScope();
        TypeDeclaration<?> owner;
        if (scope.isThisExpr() && scope.asThisExpr().getTypeName().isEmpty()) {
            owner = reference.findAncestor(TypeDeclaration.class).orElse(null);
        } else {
            owner = Types.projectType(scope).orElse(null);
        }
        if (owner == null) {
            return false;
        }
        List<MethodDeclaration> targets = owner.getMethodsByName(reference.getIdentifier());
        return !targets.isEmpty() && targets.stream().allMatch(ReturnContracts::requiresResult);
    }
}
