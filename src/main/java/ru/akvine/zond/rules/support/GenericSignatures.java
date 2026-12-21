package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Подставляет параметры типа получателя в объявления классов и методов. Например,
 * у Store&lt;V, K&gt; extends Map&lt;K, V&gt; ключ определяется вторым параметром Store.
 * Доступ к решателю синхронизирован с Types, результаты принадлежат конкретному дереву AST.
 */
public final class GenericSignatures {
    private static final int MAX_ANCESTORS = 96;
    private static final DataKey<Optional<Signature>> SIGNATURE = new DataKey<>() {};

    public record Signature(String owner, List<ResolvedType> parameters, ResolvedType result) {
        public Signature {
            parameters = List.copyOf(parameters);
        }

        public boolean acceptsObject(int index) {
            return index >= 0 && index < parameters.size() && parameters.get(index).isReferenceType()
                    && parameters.get(index).asReferenceType().getQualifiedName().equals("java.lang.Object");
        }
    }

    private GenericSignatures() {
    }

    public static Optional<Signature> of(MethodCallExpr call) {
        synchronized (Types.class) {
            if (!call.containsData(SIGNATURE)) {
                call.setData(SIGNATURE, resolve(call));
            }
            return call.getData(SIGNATURE);
        }
    }

    public static Optional<Signature> resolve(MethodCallExpr call) {
        synchronized (Types.class) {
            try {
                ResolvedMethodDeclaration method = Types.bytecodeMethod(call).orElse(null);
                if (method == null) {
                    return Optional.empty();
                }
                String owner = method.declaringType().getQualifiedName();
                Optional<ResolvedReferenceType> receiver = Optional.empty();
                if (!method.isStatic() && !method.declaringType().getTypeParameters().isEmpty()) {
                    receiver = call.getScope().flatMap(scope -> project(scope, owner));
                }
                List<ResolvedType> parameters = new ArrayList<>(method.getNumberOfParams());
                for (int i = 0; i < method.getNumberOfParams(); i++) {
                    parameters.add(substitute(method.getParam(i).getType(), receiver));
                }
                return Optional.of(new Signature(owner, parameters, substitute(method.getReturnType(), receiver)));
            } catch (RuntimeException | StackOverflowError ignored) {
                return Optional.empty();
            }
        }
    }

    public static ResolvedType substitute(ResolvedType type, Optional<ResolvedReferenceType> receiver) {
        return receiver.map(reference -> reference.typeParametersMap().replaceAll(type)).orElse(type);
    }

    public static Optional<ResolvedReferenceType> project(Expression receiver, String target) {
        return Types.resolve(receiver).flatMap(type -> project(type, target));
    }

    public static Optional<ResolvedReferenceType> project(ResolvedType type, String target) {
        if (!type.isReferenceType()) {
            return Optional.empty();
        }
        synchronized (Types.class) {
            try {
                ArrayDeque<ResolvedReferenceType> pending = new ArrayDeque<>();
                pending.add(type.asReferenceType());
                Set<String> visited = new HashSet<>();
                while (!pending.isEmpty() && visited.size() < MAX_ANCESTORS) {
                    ResolvedReferenceType current = pending.removeFirst();
                    if (target.equals(current.getQualifiedName())) {
                        return Optional.of(current);
                    }
                    if (visited.add(current.getQualifiedName())) {
                        pending.addAll(current.getDirectAncestors());
                    }
                }
            } catch (RuntimeException | StackOverflowError ignored) {
                // Частичная иерархия не доказывает ни тип, ни его отсутствие.
            }
            return Optional.empty();
        }
    }

    /**
     * В цепочке Base&lt;SELF, E&gt; решатель иногда подставляет E вместо SELF.
     * Меняем результат только когда проекция сигнатуры на получателя возвращает
     * сам тип получателя. Вызов, который действительно извлекает элемент, не меняется.
     */
    public static Optional<ResolvedType> fluentResult(MethodCallExpr call, ResolvedType inferred) {
        if (!inferred.isReferenceType() || call.getScope().isEmpty()) {
            return Optional.empty();
        }
        try {
            ResolvedReferenceType receiver = Types.resolve(call.getScope().get())
                    .filter(ResolvedType::isReferenceType)
                    .map(ResolvedType::asReferenceType)
                    .orElse(null);
            if (receiver == null || receiver.getQualifiedName().equals(inferred.asReferenceType().getQualifiedName())) {
                return Optional.empty();
            }
            boolean matchesArgument = receiver.typeParametersValues().stream()
                    .filter(ResolvedType::isReferenceType)
                    .anyMatch(argument -> argument.asReferenceType().getQualifiedName()
                            .equals(inferred.asReferenceType().getQualifiedName()));
            if (!matchesArgument) {
                return Optional.empty();
            }
            return of(call).map(Signature::result)
                    .filter(ResolvedType::isReferenceType)
                    .filter(result -> receiver.getQualifiedName().equals(result.asReferenceType().getQualifiedName()));
        } catch (RuntimeException | StackOverflowError unresolved) {
            return Optional.empty();
        }
    }

    public static Optional<String> typeArgument(Expression receiver, String target, int index) {
        synchronized (Types.class) {
            try {
                List<ResolvedType> parameters = project(receiver, target)
                        .map(ResolvedReferenceType::typeParametersValues).orElse(List.of());
                if (index >= 0 && index < parameters.size() && parameters.get(index).isReferenceType()) {
                    return Optional.of(parameters.get(index).asReferenceType().getQualifiedName());
                }
            } catch (RuntimeException | StackOverflowError ignored) {
                // Например, отсутствует библиотека, из которой взят аргумент типа.
            }
            return Optional.empty();
        }
    }
}
