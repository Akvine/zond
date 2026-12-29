package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import ru.akvine.zond.loaders.StaticMemberImports;

/** Конкретный результат статического импорта из JAR, не зависящий от места вызова. */
public final class StaticOverloads {
    private StaticOverloads() {
    }

    public static boolean imported(MethodCallExpr call, ResolvedMethodDeclaration target) {
        return target instanceof JavassistMethodDeclaration && target.isStatic()
                && StaticMemberImports.matches(call, target.declaringType().getQualifiedName());
    }

    public static boolean literalCall(MethodCallExpr call) {
        if (call.getScope().isPresent() || call.getTypeArguments().isPresent() || call.getArguments().size() > 2) {
            return false;
        }
        for (Expression argument : call.getArguments()) {
            if (!argument.isLiteralExpr() || argument.isNullLiteralExpr() || argument.isDoubleLiteralExpr()) {
                return false;
            }
        }
        return true;
    }

    // В аргументах только литералы. Не запрашиваем тип составного выражения в ходе его же разрешения.
    public static ResolvedType result(MethodCallExpr call) {
        if (literalCall(call)) {
            try {
                ResolvedMethodDeclaration method = CallOverloads.imported(call);
                if (method == null && call.findCompilationUnit().map(StaticMemberImports::of)
                        .filter(imports -> imports.mayProvide(call.getNameAsString())).isPresent()) {
                    Types.bytecodeMethod(call);
                    method = CallOverloads.imported(call);
                }
                if (method != null && method.getTypeParameters().isEmpty()) {
                    ResolvedType type = method.getReturnType();
                    if (type.isPrimitive() || type.isReferenceType() && type.asReferenceType().typeParametersValues().isEmpty()) {
                        return type;
                    }
                }
            } catch (RuntimeException | StackOverflowError unavailable) {
                // Частичная сигнатура не исключает разрешения по самому выражению.
            }
        }
        return call.calculateResolvedType();
    }
}
