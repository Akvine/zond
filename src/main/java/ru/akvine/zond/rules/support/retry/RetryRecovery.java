package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodSignatures;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Подбор обработчика по имени, исключению, результату и префиксу параметров исходного метода. */
public final class RetryRecovery {
    private static final Map<String, String> BOX = Map.of("byte", "Byte", "short", "Short", "int", "Integer",
            "long", "Long", "char", "Character", "float", "Float", "double", "Double", "boolean", "Boolean");

    private RetryRecovery() {
    }

    public static List<MethodDeclaration> candidates(ClassOrInterfaceDeclaration owner) {
        List<MethodDeclaration> methods = new ArrayList<>();
        ClassOrInterfaceDeclaration current = owner;
        for (int i = 0; i < 16 && current != null; i++) {
            for (MethodDeclaration candidate : current.getMethods()) {
                if (candidate.isAbstract() || candidate.isStatic() || current != owner && candidate.isPrivate()) {
                    continue;
                }
                if (Annotations.findEffective(candidate, Set.of("Recover"))
                        .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.retry.annotation"))
                        .isPresent()) {
                    methods.add(candidate);
                }
            }
            if (current.getExtendedTypes().isEmpty()) {
                break;
            }
            ClassOrInterfaceType parent = current.getExtendedTypes().get(0);
            TypeDeclaration<?> declaration = ProjectDeclarations.of(parent).find(parent.getNameAsString(), parent).orElse(null);
            current = declaration instanceof ClassOrInterfaceDeclaration type ? type : null;
        }
        return methods;
    }

    public static boolean covered(MethodDeclaration method, RetryPolicy policy, List<MethodDeclaration> handlers) {
        RetryFailures filters = RetryFailures.of(policy);
        Set<String> failures = new LinkedHashSet<>(filters.included());
        if (failures.isEmpty()) {
            method.getThrownExceptions().forEach(type -> failures.add(LocalTypes.typeName(type)));
        }
        if (failures.isEmpty()) {
            failures.add(RetryFailures.directThrow(method));
        }
        for (String failure : failures) {
            if (filters.retries(failure) && filters.handles(failure)
                    && handlers.stream().noneMatch(handler -> matches(method, policy, handler, failure))) {
                return false;
            }
        }
        return true;
    }

    public static boolean completes(MethodDeclaration method, RetryPolicy policy, String failure) {
        if (policy.family() != RetryPolicy.Family.SPRING_RETRY || failure.isBlank()
                || !RetryFailures.of(policy).handles(failure)
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        List<MethodDeclaration> matching = candidates(owner).stream()
                .filter(handler -> matches(method, policy, handler, failure)).toList();
        return !matching.isEmpty() && matching.stream().allMatch(RetryRecovery::simpleReturn);
    }

    public static boolean simpleReturn(MethodDeclaration handler) {
        if (handler.getBody().isEmpty()) {
            return false;
        }
        List<Statement> body = handler.getBody().get().getStatements();
        if (body.isEmpty()) {
            return handler.getType().isVoidType();
        }
        return body.size() == 1 && body.getFirst().isReturnStmt() && body.getFirst().asReturnStmt().getExpression()
                .map(expression -> expression.isLiteralExpr() || expression.isNameExpr()).orElse(true);
    }

    public static boolean matches(MethodDeclaration method, RetryPolicy policy, MethodDeclaration handler, String failure) {
        String named = RetryValues.member(policy.annotation(), "recover");
        if (named != null && !named.isBlank() && !named.equals(handler.getNameAsString())) {
            return false;
        }
        if (!accepts(handler.getType(), method.getType(), true)) {
            return false;
        }
        int start = 0;
        if (!handler.getParameters().isEmpty()) {
            String type = LocalTypes.typeName(handler.getParameter(0).getType());
            if (type.endsWith("Exception") || type.endsWith("Error")
                    || RetryFailures.hierarchy(handler, type).contains("Throwable")) {
                if (!failure.isBlank() && !type.equals("Throwable")
                        && !RetryFailures.hierarchy(method, failure).contains(type)) {
                    return false;
                }
                start = 1;
            }
        }
        if (handler.getParameters().size() - start > method.getParameters().size()) {
            return false;
        }
        for (int i = start; i < handler.getParameters().size(); i++) {
            if (!accepts(handler.getParameter(i).getType(), method.getParameter(i - start).getType(), false)) {
                return false;
            }
        }
        return true;
    }

    public static boolean accepts(Type expected, Type actual, boolean result) {
        if (expected.isVoidType() || actual.isVoidType()) {
            return expected.isVoidType() && actual.isVoidType();
        }
        String formal = LocalTypes.typeName(expected);
        String supplied = LocalTypes.typeName(actual);
        if (!result) {
            formal = BOX.getOrDefault(formal, formal);
            supplied = BOX.getOrDefault(supplied, supplied);
        }
        if (formal.equals(supplied)) {
            if (expected instanceof ClassOrInterfaceType target && actual instanceof ClassOrInterfaceType source) {
                String first = MethodSignatures.qualifiedName(target).orElse(null);
                String second = MethodSignatures.qualifiedName(source).orElse(null);
                if (first != null && second != null && !first.equals(second)) {
                    return false;
                }
                if (result && target.getTypeArguments().isPresent() && source.getTypeArguments().isPresent()) {
                    return target.getTypeArguments().equals(source.getTypeArguments());
                }
            }
            return true;
        }
        if (formal.equals("Object") && (!result || !actual.isPrimitiveType())) {
            return true;
        }
        ResolvedType target = Types.resolve(expected).orElse(null);
        ResolvedType source = Types.resolve(actual).orElse(null);
        if (source != null && target != null) {
            try {
                return target.isAssignableBy(source);
            } catch (RuntimeException | StackOverflowError ignored) {
                // Частичный classpath. Проверяем известную цепочку extends.
            }
        }
        return RetryFailures.hierarchy(actual, supplied).contains(formal)
                || formal.equals("Number") && Set.of("Integer", "Double", "Short", "Long", "Float", "Byte").contains(supplied)
                || formal.equals("CharSequence") && supplied.equals("String");
    }
}
