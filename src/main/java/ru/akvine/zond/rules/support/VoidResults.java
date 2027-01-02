package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;

import java.util.Set;

/** Void не несёт полезного значения. Завершение и исключение наблюдаются при самом ожидании. */
public final class VoidResults {
    private static final Set<String> FUTURES = Set.of("java.util.concurrent.Future",
            "java.util.concurrent.CompletableFuture", "java.util.concurrent.FutureTask");

    private VoidResults() {
    }

    public static boolean completionOnly(MethodCallExpr call) {
        if (Types.resolve(call).filter(type -> type.isVoid() || type.isReferenceType()
                && type.asReferenceType().getQualifiedName().equals("java.lang.Void")).isPresent()) {
            return true;
        }
        String name = call.getNameAsString();
        if (call.getScope().isEmpty() || !(name.equals("block") || name.equals("get") || name.equals("join"))) {
            return false;
        }
        Expression receiver = Nodes.unwrap(call.getScope().get());
        if (Types.resolve(receiver).filter(type -> type.isReferenceType()).map(type -> type.asReferenceType())
                .filter(type -> name.equals("block") ? type.getQualifiedName().equals("reactor.core.publisher.Mono")
                        : FUTURES.contains(type.getQualifiedName()))
                .filter(type -> type.typeParametersValues().size() == 1)
                .map(type -> type.typeParametersValues().getFirst())
                .filter(type -> type.isReferenceType() && type.asReferenceType().getQualifiedName().equals("java.lang.Void"))
                .isPresent()) {
            return true;
        }
        Type declared = receiver instanceof MethodCallExpr factory
                ? java.util.Optional.ofNullable(CallFrame.declared(factory)).map(MethodDeclaration::getType).orElse(null)
                : LibraryTypes.declared(receiver).orElse(null);
        return declared != null && (name.equals("block")
                ? LibraryTypes.isType(declared, "reactor.core.publisher.Mono")
                : FUTURES.stream().anyMatch(owner -> LibraryTypes.isType(declared, owner)))
                && LibraryTypes.argument(declared, 0).filter(payload -> LibraryTypes.isType(payload, "java.lang.Void")).isPresent();
    }
}
