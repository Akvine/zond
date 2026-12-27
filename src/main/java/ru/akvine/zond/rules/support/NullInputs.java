package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.Set;

/** Контракты фабрик и коллекторов JDK. Библиотечная семантика зависит от владельца вызова. */
public final class NullInputs {
    private static final Set<String> LOOKUPS = Set.of(
            "contains", "indexOf", "lastIndexOf", "containsKey", "containsValue", "get", "getOrDefault");
    private static final Set<String> COLLECTORS = Set.of("toMap", "toUnmodifiableMap", "toConcurrentMap",
            "groupingBy", "groupingByConcurrent", "toUnmodifiableList", "toUnmodifiableSet");

    private NullInputs() {
    }

    public static boolean immutableFactory(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "of", "copyOf" -> LibrarySymbols.on(call, "java.util.List")
                    || LibrarySymbols.on(call, "java.util.Set") || LibrarySymbols.on(call, "java.util.Map");
            case "ofEntries", "entry" -> LibrarySymbols.on(call, "java.util.Map");
            default -> false;
        };
    }

    public static boolean collector(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!COLLECTORS.contains(name)) {
            return false;
        }
        if (LibrarySymbols.on(call, "java.util.stream.Collectors")) {
            return true;
        }
        // В неполном файле без импортов контракт можно восстановить по collect(toMap(...)).
        if (call.getScope().isPresent() || !(call.getParentNode().orElse(null) instanceof MethodCallExpr use)
                || !use.getNameAsString().equals("collect") || use.getArguments().size() != 1
                || use.getArgument(0) != call || Types.isDeclaredInProject(call)) {
            return false;
        }
        return call.findCompilationUnit().filter(unit -> unit.getImports().stream()
                .noneMatch(item -> item.isStatic() && (item.isAsterisk()
                        || item.getNameAsString().endsWith("." + name))))
                .filter(unit -> unit.findFirst(MethodDeclaration.class, method -> method.getNameAsString().equals(name))
                        .isEmpty()).isPresent();
    }

    public static boolean lookup(MethodCallExpr call) {
        return LOOKUPS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                && call.getScope().isPresent();
    }

    public static MethodCallExpr immutableSource(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator declarator
                && declarator.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()) {
            value = declarator.getInitializer().map(Nodes::unwrap).orElse(value);
        }
        return value instanceof MethodCallExpr call && immutableFactory(call) ? call : null;
    }

    // Для изменяемой копии нужна гарантия, что она не могла попасть к другому владельцу.
    private static boolean localWithoutEscape(Expression owner) {
        if (!(owner instanceof NameExpr name) || LocalTypes.stableLocal(name).isEmpty()) {
            return false;
        }
        return Nodes.enclosingCallable(name).filter(method -> method.findFirst(NameExpr.class, other ->
                other != name && other.getNameAsString().equals(name.getNameAsString())
                        && !(other.getParentNode().orElse(null) instanceof MethodCallExpr call
                        && call.getScope().orElse(null) == other
                        && Set.of("get", "containsKey", "containsValue", "size", "isEmpty")
                        .contains(call.getNameAsString()))).isEmpty()).isPresent();
    }

    /** Запрос существующего ключа неизменяемой карты или её неизменённой копии. */
    public static boolean knownMapping(MethodCallExpr get) {
        if (!get.getNameAsString().equals("get") || get.getArguments().size() != 1 || get.getScope().isEmpty()) {
            return false;
        }
        Expression owner = Nodes.unwrap(get.getScope().get());
        Expression source = LocalTypes.initialExpression(owner);
        if (source instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                && copy.getAnonymousClassBody().isEmpty()
                && Set.of("HashMap", "LinkedHashMap").contains(copy.getType().getNameAsString())
                && LibraryTypes.isType(copy.getType(), "java.util." + copy.getType().getNameAsString())
                && (owner == copy || localWithoutEscape(owner))) {
            source = LocalTypes.initialExpression(copy.getArgument(0));
        }
        if (!(source instanceof MethodCallExpr factory)) {
            return false;
        }
        boolean immutable = factory.getNameAsString().equals("of") && LibrarySymbols.on(factory, "java.util.Map");
        if (!immutable && !(factory.getNameAsString().equals("singletonMap")
                && LibrarySymbols.on(factory, "java.util.Collections"))) {
            return false;
        }
        Expression key = LocalTypes.initialExpression(get.getArgument(0));
        if (!key.isLiteralExpr()) {
            return false;
        }
        for (int i = 0; i + 1 < factory.getArguments().size(); i += 2) {
            if (key.equals(LocalTypes.initialExpression(factory.getArgument(i)))) {
                Expression value = LocalTypes.initialExpression(factory.getArgument(i + 1));
                return immutable || value.isLiteralExpr() && !value.isNullLiteralExpr() || value.isObjectCreationExpr();
            }
        }
        return false;
    }
}
