package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Прокси реализует удалённые методы контракта. Тело default-метода проверяет обычный граф вызовов. */
public final class HttpEndpoints {
    private static final Set<String> CONTRACTS = Set.of("FeignClient", "HttpExchange");
    private static final Set<String> REQUESTS = Set.of("HttpExchange", "GetExchange", "PostExchange", "PutExchange",
            "DeleteExchange", "PatchExchange", "RequestLine", "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD");

    private HttpEndpoints() {
    }

    public static boolean implicit(MethodCallExpr call) {
        return Nodes.enclosingCallable(call).filter(MethodDeclaration.class::isInstance)
                .flatMap(method -> method.getParentNode())
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast)
                .filter(ClassOrInterfaceDeclaration::isInterface).filter(owner -> matches(call, owner)).isPresent();
    }

    public static boolean matches(MethodCallExpr call, TypeDeclaration<?> type) {
        if (!(type instanceof ClassOrInterfaceDeclaration owner) || !owner.isInterface()) {
            return false;
        }
        String method = call.getNameAsString();
        List<MethodDeclaration> overloads = declarations(owner, method);
        if (overloads.size() == 1) {
            MethodDeclaration declaration = overloads.getFirst();
            return MethodSignatures.acceptsArity(declaration, call.getArguments().size())
                    && remote(owner, declaration);
        }
        if (overloads.isEmpty()) {
            return false;
        }
        Optional<MethodDeclaration> selected = StandardOverloads.select(call, overloads)
                .or(() -> MethodCalls.findCallee(call, overloads));
        return selected.map(declaration -> remote(owner, declaration)).orElseGet(() ->
                overloads.stream().allMatch(declaration -> remote(owner, declaration)));
    }

    public static boolean matches(MethodReferenceExpr reference, ClassOrInterfaceDeclaration owner) {
        if (!owner.isInterface()) {
            return false;
        }
        List<MethodDeclaration> methods = ReferenceOverloads.select(reference,
                declarations(owner, reference.getIdentifier()));
        return !methods.isEmpty() && methods.stream().allMatch(method -> remote(owner, method));
    }

    public static List<MethodDeclaration> declarations(ClassOrInterfaceDeclaration owner, String name) {
        return VisibleMethods.of(owner, name);
    }

    public static boolean remote(ClassOrInterfaceDeclaration client, MethodDeclaration method) {
        if (method.isStatic() || method.isPrivate() || method.getBody().isPresent()) {
            return false;
        }
        if (Annotations.hasAny(method, REQUESTS) || Annotations.hasAny(client, CONTRACTS)) {
            return true;
        }
        return method.getParentNode().filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast)
                .filter(type -> type != client && Annotations.hasAny(type, CONTRACTS)).isPresent();
    }
}
