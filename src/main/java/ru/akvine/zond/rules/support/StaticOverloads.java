package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import ru.akvine.zond.loaders.StaticMemberImports;

/** Вывод типа статического импорта после точного выбора перегрузки из JAR. */
public final class StaticOverloads {
    private StaticOverloads() {
    }

    public static boolean imported(MethodCallExpr call, ResolvedMethodDeclaration target) {
        return target instanceof JavassistMethodDeclaration && target.isStatic()
                && StaticMemberImports.matches(call, target.declaringType().getQualifiedName());
    }

    public static ResolvedType result(MethodCallExpr call) {
        CallOverloads.ImportedMethod selected = select(call);
        if (selected == null) {
            return Types.concreteSourceResult(call).orElseGet(call::calculateResolvedType);
        }
        try {
            if (selected.method().getTypeParameters().isEmpty()) {
                ResolvedType type = selected.method().getReturnType();
                if (type.isPrimitive() || type.isReferenceType()) {
                    return type;
                }
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            // Частичная сигнатура не исключает вывода по выражению.
        }
        if (call.getParentNode().orElse(null) instanceof MethodCallExpr use && use.getScope().orElse(null) == call) {
            return selected.receiverType(call);
        }
        return call.calculateResolvedType();
    }

    public static CallOverloads.ImportedMethod select(MethodCallExpr call) {
        if (!eligible(call)) {
            return null;
        }
        try {
            ResolvedMethodDeclaration target = Types.selectedMethod(call).orElse(null);
            if (target instanceof JavassistMethodDeclaration && target.isStatic()) {
                CallOverloads.ImportedMethod selected = CallOverloads.importedMethod(call);
                if (selected != null && selected.method() == target) {
                    return selected;
                }
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            // Разрешение частичного classpath продолжится через стандартный путь JavaParser.
        }
        return null;
    }

    public static boolean eligible(MethodCallExpr call) {
        if (call.getScope().isPresent() || call.getTypeArguments().isPresent() || call.getArguments().size() > 2) {
            return false;
        }
        for (Expression argument : call.getArguments()) {
            if (!(argument.isNameExpr() || argument.isFieldAccessExpr() || argument.isArrayAccessExpr()
                    || argument.isMethodCallExpr() || argument.isLiteralExpr() && !argument.isNullLiteralExpr())) {
                return false;
            }
        }
        return MethodReceivers.standardResolver(call)
                && call.findCompilationUnit().map(StaticMemberImports::of)
                .filter(imports -> imports.mayProvide(call.getNameAsString())).isPresent();
    }
}
