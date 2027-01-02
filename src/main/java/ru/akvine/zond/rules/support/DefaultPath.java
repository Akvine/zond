package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

/** Путь в файловой системе по умолчанию сохраняет провайдера при resolve(String). У URI.resolve такого свойства нет. */
public final class DefaultPath {
    private static final int LIMIT = 24;

    private DefaultPath() {
    }

    public static boolean local(Expression input) {
        return local(input, LIMIT);
    }

    private static boolean local(Expression input, int budget) {
        if (budget <= 0) {
            return false;
        }
        Expression current = LocalTypes.initialExpression(input);
        if (current.isNameExpr() || current.isFieldAccessExpr()) {
            if (LocalTypes.findDeclaration(current).orElse(null) instanceof VariableDeclarator variable
                    && variable.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()
                    && variable.getInitializer().isPresent()) {
                return local(variable.getInitializer().get(), budget - 1);
            }
            return false;
        }
        if (current instanceof ObjectCreationExpr file) {
            return file.getAnonymousClassBody().isEmpty() && LibraryTypes.compatible(file.getType(), "java.io.File");
        }
        if (!(current instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        if (method.equals("of") && LibrarySymbols.on(call, "java.nio.file.Path")
                || method.equals("get") && LibrarySymbols.on(call, "java.nio.file.Paths")) {
            return !call.getArguments().isEmpty()
                    && (call.getArguments().size() > 1 || UrlOrigins.stringPath(call.getArgument(0)));
        }
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression base = call.getScope().get();
        if (call.getArguments().isEmpty()) {
            return switch (method) {
                case "toPath", "getParent", "getFileName", "normalize", "toAbsolutePath", "toRealPath", "getRoot" ->
                        local(base, budget - 1);
                default -> false;
            };
        }
        if (call.getArguments().size() != 1 || !Evidence.named(call, "resolve", "resolveSibling")) {
            return false;
        }
        Expression child = call.getArgument(0);
        if (UrlOrigins.stringPath(child)) {
            return local(base, budget - 1);
        }
        // Абсолютный Path может заменить базовый каталог, включая его провайдера.
        return local(child, budget / 2) && local(base, budget / 2);
    }
}
