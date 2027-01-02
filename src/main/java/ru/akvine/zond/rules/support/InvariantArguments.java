package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeParameterDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.List;

/** В вызове f(условие ? a : b) обе ветви могут реализовывать один и тот же инвариантный Handler&lt;T&gt;. */
public final class InvariantArguments {
    private InvariantArguments() {
    }

    /** Подставляем T до потери информации при вычислении общего предка двух выражений. */
    public static ResolvedType result(MethodCallExpr call) {
        if (call.getTypeArguments().isPresent()) {
            return null;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (Nodes.unwrap(call.getArgument(i)) instanceof ConditionalExpr choice) {
                try {
                    return infer(call, i, choice);
                } catch (RuntimeException | StackOverflowError unavailable) {
                    return null;
                }
            }
        }
        return null;
    }

    private static ResolvedType infer(MethodCallExpr call, int index, ConditionalExpr choice) {
        ResolvedMethodDeclaration method = Types.selectedMethod(call).orElse(null);
        if (method == null || method.getNumberOfParams() != call.getArguments().size() || method.hasVariadicParameter()
                || method.getTypeParameters().size() != 1 || !method.declaringType().getTypeParameters().isEmpty()) {
            return null;
        }
        ResolvedType parameter = method.getParam(index).getType();
        if (!parameter.isReferenceType()) {
            return null;
        }
        ResolvedReferenceType formal = parameter.asReferenceType();
        List<ResolvedType> slots = formal.typeParametersValues();
        ResolvedTypeParameterDeclaration variable = method.getTypeParameters().getFirst();
        if (slots.size() != 1 || !slots.getFirst().isTypeVariable()
                || !slots.getFirst().asTypeVariable().asTypeParameter().declaredOnMethod()
                || !variable.getName().equals(slots.getFirst().asTypeVariable().asTypeParameter().getName())) {
            return null;
        }
        ResolvedType left = argument(choice.getThenExpr(), formal.getQualifiedName());
        ResolvedType right = argument(choice.getElseExpr(), formal.getQualifiedName());
        if (left == null || right == null || !left.describe().equals(right.describe())) {
            return null;
        }
        ResolvedType result = method.getReturnType().replaceTypeVariables(variable, left);
        return concrete(result, 0) ? result : null;
    }

    private static ResolvedType argument(Expression expression, String owner) {
        ResolvedReferenceType projection = GenericSignatures.project(Nodes.unwrap(expression), owner).orElse(null);
        if (projection == null || projection.isRawType()) {
            return null;
        }
        List<ResolvedType> slots = projection.typeParametersValues();
        return slots.size() == 1 && concrete(slots.getFirst(), 0) ? slots.getFirst() : null;
    }

    private static boolean concrete(ResolvedType value, int depth) {
        if (depth > 6 || !value.isReferenceType() || value.asReferenceType().isRawType()) {
            return false;
        }
        for (ResolvedType argument : value.asReferenceType().typeParametersValues()) {
            if (!concrete(argument, depth + 1)) {
                return false;
            }
        }
        return true;
    }
}
