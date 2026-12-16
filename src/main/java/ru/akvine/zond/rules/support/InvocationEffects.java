package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodLikeDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.List;
import java.util.Optional;

/** Проверка контракта throws для вызова целиком, включая вычисление его аргументов. */
public final class InvocationEffects {
    private InvocationEffects() {
    }

    public static boolean excludes(MethodCallExpr call, ReferenceType exception) {
        synchronized (Types.class) {
            try {
                Optional<ResolvedType> expected = Types.resolve(exception);
                if (expected.isEmpty() || !expected.get().isReferenceType()) {
                    return simpleLocalDelegate(call);
                }
                List<MethodCallExpr> calls = call.findAll(MethodCallExpr.class);
                for (MethodCallExpr nested : calls) {
                    Optional<ResolvedMethodDeclaration> target = Types.bytecodeMethod(nested);
                    if (target.isEmpty() || !disjoint(target.get(), expected.get())) {
                        return false;
                    }
                }
                for (ObjectCreationExpr creation : call.findAll(ObjectCreationExpr.class)) {
                    if (creation.getAnonymousClassBody().isPresent() || !disjoint(creation.resolve(), expected.get())) {
                        return false;
                    }
                }
                return true;
            } catch (RuntimeException | StackOverflowError unresolved) {
                // У неполного classpath нет доказательства отсутствия проверяемого исключения.
                return false;
            }
        }
    }

    public static boolean disjoint(ResolvedMethodLikeDeclaration target, ResolvedType expected) {
        for (ResolvedType declared : target.getSpecifiedExceptions()) {
            if (!declared.isReferenceType() || expected.isAssignableBy(declared) || declared.isAssignableBy(expected)) {
                return false;
            }
        }
        return true;
    }

    public static boolean simpleLocalDelegate(MethodCallExpr call) {
        if (call.getScope().isPresent() || call.getArguments().stream().anyMatch(InvocationEffects::complex)) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = call.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null || !owner.getExtendedTypes().isEmpty() || !owner.getImplementedTypes().isEmpty()) {
            return false;
        }
        List<MethodDeclaration> matching = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> ReturnContracts.accepts(method, call.getArguments().size())).toList();
        return matching.size() == 1 && matching.getFirst().isStatic()
                && matching.getFirst().getThrownExceptions().isEmpty()
                && call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                        .noneMatch(item -> item.isStatic() && (item.isAsterisk()
                                || item.getNameAsString().endsWith("." + call.getNameAsString())));
    }

    public static boolean complex(Expression argument) {
        return !argument.isNameExpr() && !argument.isLiteralExpr();
    }
}
