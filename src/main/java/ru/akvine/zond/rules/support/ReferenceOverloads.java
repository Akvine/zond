package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.ArrayList;
import java.util.List;

/** Различает точное совпадение и неоднозначный вызов с преобразованием аргументов. */
public final class ReferenceOverloads {
    private ReferenceOverloads() {
    }

    public static List<MethodDeclaration> select(MethodReferenceExpr reference, List<MethodDeclaration> methods) {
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
            if (matches(inputs.types(), offset, method)) {
                exact.add(method);
            }
        }
        if (exact.size() == 1) {
            return List.of(exact.getFirst());
        }
        if (bound && possible.size() > 1 && inputs.types().size() == 1) {
            MethodDeclaration result = StandardOverloads.select(inputs.types().getFirst(), possible).orElse(null);
            if (result != null) {
                return List.of(result);
            }
        }
        return possible.isEmpty() ? methods : List.copyOf(possible);
    }

    public static boolean matches(List<ErasedParameter> types, int offset, MethodDeclaration method) {
        if (method.getParameters().size() + offset != types.size()) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter parameter = method.getParameter(i);
            if (ElementTypes.isTypeVariable(parameter.getType().getElementType())
                    || !types.get(i + offset).compatible(parameter)) {
                return false;
            }
        }
        return true;
    }

    public static boolean bound(MethodReferenceExpr reference) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (!scope.isTypeExpr() && !scope.isNameExpr()) {
            return true;
        }
        String name = scope.isTypeExpr() ? scope.asTypeExpr().getType().asString() : scope.asNameExpr().getNameAsString();
        return LocalTypes.findDeclaration(reference, name).isPresent();
    }
}
