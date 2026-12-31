package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.ArrayList;
import java.util.List;

/** Различает точное совпадение и неоднозначный вызов с преобразованием аргументов. */
public final class ReferenceOverloads {
    private ReferenceOverloads() {
    }

    public static List<MethodDeclaration> select(MethodReferenceExpr reference, List<MethodDeclaration> methods) {
        TypeDeclaration<?> owner = !methods.isEmpty() && methods.getFirst().getParentNode().orElse(null)
                instanceof TypeDeclaration<?> type ? type : null;
        return select(reference, owner, methods);
    }

    public static List<MethodDeclaration> select(MethodReferenceExpr reference, TypeDeclaration<?> owner,
                                                 List<MethodDeclaration> methods) {
        if (methods.size() < 2) {
            return methods;
        }
        ReferenceInputs inputs = ReferenceInputs.of(reference);
        if (inputs == null) {
            return methods;
        }
        boolean bound = bound(reference);
        List<MethodDeclaration> possible = new ArrayList<>();
        List<MethodDeclaration> exact = new ArrayList<>();
        for (MethodDeclaration method : methods) {
            if (bound && method.isStatic()) {
                continue;
            }
            // Type::method передаёт объект первым аргументом, instance::method его уже захватил.
            int offset = !method.isStatic() && !bound ? 1 : 0;
            int count = inputs.types().size() - offset;
            if (count < 0 || !MethodSignatures.acceptsArity(method, count)) {
                continue;
            }
            possible.add(method);
            if (matches(inputs.types(), offset, method, owner)) {
                exact.add(method);
            }
        }
        if (exact.size() == 1) {
            return List.of(exact.getFirst());
        }
        if (possible.size() > 1 && possible.size() <= 32) {
            MethodDeclaration result = choose(owner, inputs, possible, bound);
            if (result != null) {
                return List.of(result);
            }
        }
        return possible.isEmpty() ? methods : List.copyOf(possible);
    }

    public static MethodDeclaration choose(TypeDeclaration<?> owner, ReferenceInputs inputs,
                                           List<MethodDeclaration> possible, boolean bound) {
        boolean isStatic = possible.getFirst().isStatic();
        if (possible.stream().anyMatch(method -> method.isStatic() != isStatic)) {
            return null;
        }
        int offset = bound || isStatic ? 0 : 1;
        List<InvocationType> arguments = new ArrayList<>();
        for (int i = offset; i < inputs.types().size(); i++) {
            Class<?> type = StandardOverloads.standard(inputs.types().get(i));
            if (type == null) {
                return null;
            }
            arguments.add(InvocationType.plain(type));
        }
        return InvocationOverloads.select(owner, possible, arguments).orElse(null);
    }

    public static boolean matches(List<ErasedParameter> types, int offset, MethodDeclaration method,
                                  TypeDeclaration<?> owner) {
        if (method.getParameters().size() + offset != types.size()) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter parameter = method.getParameter(i);
            MethodSignatures.ParameterType type = MethodSignatures.parameterType(parameter, owner);
            if (type.unresolved() || !types.get(i + offset).compatible(type)) {
                return false;
            }
        }
        return true;
    }

    public static boolean bound(MethodReferenceExpr reference) {
        return ReferenceReceiver.bound(reference);
    }
}
