package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeParameterDeclaration;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import ru.akvine.zond.loaders.FileSystemSourceLoader;

import java.util.List;

/** Для метода с результатом {@code T} подставляем параметр объявившего его класса с учётом наследования. */
public final class DeclaredResults {
    private static final DataKey<ResolvedType> PROJECTED = new DataKey<>() {
    };

    private DeclaredResults() {
    }

    public static ResolvedType known(MethodCallExpr call) {
        return call.containsData(PROJECTED) ? call.getData(PROJECTED) : null;
    }

    public static ResolvedType of(MethodCallExpr call) {
        ResolvedType result = known(call);
        return result != null ? result : infer(call);
    }

    private static ResolvedType remember(MethodCallExpr call, ResolvedType result) {
        if (result != null) {
            call.setData(PROJECTED, result);
        }
        return result;
    }

    private static ResolvedType infer(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null || call.getTypeArguments().isPresent()
                || !MethodReceivers.standardResolver(call)) {
            return null;
        }
        try {
            ResolvedMethodDeclaration method = Types.selectedMethod(call).orElse(null);
            if (!(method instanceof JavassistMethodDeclaration) || method.isStatic()) {
                return null;
            }
            ResolvedType result = method.getReturnType();
            if (!result.isTypeVariable()) {
                if (method.getTypeParameters().isEmpty()
                        && (result.isPrimitive() || result.isVoid()
                        || result.isReferenceType() && result.asReferenceType().typeParametersValues().isEmpty())) {
                    // Только результат проекции меняет выбор следующего метода в цепочке.
                    return receiver instanceof MethodCallExpr parent && known(parent) != null
                            ? remember(call, result) : result;
                }
                return null;
            }
            String name = result.asTypeVariable().asTypeParameter().getName();
            List<ResolvedTypeParameterDeclaration> variables = method.getTypeParameters();
            if (variables.isEmpty()) {
                return remember(call, project(receiver, method.declaringType(), name));
            }
            if (variables.size() == 1 && variables.getFirst().getName().equals(name)) {
                return remember(call, boxedIdentity(call, method, name));
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            // Отсутствие сигнатуры не мешает обычному выводу типа выражения.
        }
        return null;
    }

    private static ResolvedType project(Expression receiver, ResolvedReferenceTypeDeclaration owner, String name) {
        List<ResolvedTypeParameterDeclaration> parameters = owner.getTypeParameters();
        for (int i = 0; i < parameters.size(); i++) {
            if (!parameters.get(i).getName().equals(name)) {
                continue;
            }
            ResolvedReferenceType projection = GenericSignatures.project(receiver, owner.getQualifiedName()).orElse(null);
            if (projection == null || projection.isRawType()) {
                return null;
            }
            List<ResolvedType> arguments = projection.typeParametersValues();
            return arguments.size() == parameters.size() ? arguments.get(i) : null;
        }
        return null;
    }

    /** У метода вида {@code <T> T apply(T x)} собственная T скрывает одноимённый параметр класса. */
    private static ResolvedType boxedIdentity(MethodCallExpr call, ResolvedMethodDeclaration method, String name) {
        if (call.getArguments().size() != 1 || method.getNumberOfParams() != 1 || method.hasVariadicParameter()) {
            return null;
        }
        ResolvedType parameter = method.getParam(0).getType();
        if (!parameter.isTypeVariable() || !name.equals(parameter.asTypeVariable().asTypeParameter().getName())) {
            return null;
        }
        ResolvedType actual = Types.resolve(call.getArgument(0)).orElse(null);
        if (actual == null || !actual.isPrimitive()) {
            return null;
        }
        String wrapper = actual.asPrimitive().getBoxTypeQName();
        return new ReferenceTypeImpl(call.findCompilationUnit().orElseThrow()
                .getData(FileSystemSourceLoader.TYPE_SOLVER).solveType(wrapper));
    }
}
