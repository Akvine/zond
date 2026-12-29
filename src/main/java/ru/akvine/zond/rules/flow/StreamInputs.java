package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Когда filter(Objects::isNull) не пропустит ни одного элемента к следующему обработчику. */
public final class StreamInputs {
    private static final String STREAM = "java.util.stream.Stream";
    private static final String COLLECTIONS = "java.util.Collections";
    private static final String ARRAYS = "java.util.Arrays";

    public static boolean factory(Expression source, boolean collection) {
        if (!(source instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        if (!collection) {
            return (method.equals("of") || method.equals("ofNullable") || method.equals("empty"))
                    && LibrarySymbols.qualified(call, STREAM)
                    || method.equals("stream") && LibrarySymbols.qualified(call, ARRAYS);
        }
        return switch (method) {
            case "asList" -> LibrarySymbols.qualified(call, ARRAYS);
            case "of", "copyOf" -> LibrarySymbols.qualified(call, "java.util.List")
                    || LibrarySymbols.qualified(call, "java.util.Set");
            case "singleton", "singletonList", "nCopies", "emptyList", "emptySet",
                    "unmodifiableCollection", "unmodifiableList", "unmodifiableSet" ->
                    LibrarySymbols.qualified(call, COLLECTIONS);
            default -> false;
        };
    }

    public static boolean excludesNull(Expression source) {
        Expression initial = LocalTypes.initialExpression(source);
        if (!(initial instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        return switch (method) {
            case "ofNullable", "empty" -> LibrarySymbols.qualified(call, STREAM);
            case "emptyList", "emptySet" -> LibrarySymbols.qualified(call, COLLECTIONS);
            case "of", "copyOf" -> LibrarySymbols.qualified(call, "java.util.List")
                    || LibrarySymbols.qualified(call, "java.util.Set")
                    || method.equals("of") && LibrarySymbols.qualified(call, STREAM) && fixedArguments(call);
            case "singleton", "singletonList" -> LibrarySymbols.qualified(call, COLLECTIONS)
                    && call.getArguments().size() == 1 && nonNull(call.getArgument(0));
            case "nCopies" -> LibrarySymbols.qualified(call, COLLECTIONS)
                    && call.getArguments().size() == 2 && nonNull(call.getArgument(1));
            case "asList" -> LibrarySymbols.qualified(call, ARRAYS) && fixedArguments(call)
                    && (source == initial || onlyRead(source, call));
            default -> false;
        };
    }

    public static boolean fixedArguments(MethodCallExpr factory) {
        if (factory.getArguments().size() == 1) {
            Expression item = Nodes.unwrap(factory.getArgument(0));
            // Массив varargs может содержать null, хотя сам массив создан в точке вызова.
            if (item.isArrayCreationExpr() || item.isArrayInitializerExpr() || !item.isLiteralExpr()
                    && !item.isObjectCreationExpr() && LocalTypes.typeOf(item).filter(type -> !type.endsWith("[]")).isEmpty()) {
                return false;
            }
        }
        return factory.getArguments().stream().allMatch(StreamInputs::nonNull);
    }

    public static boolean nonNull(Expression item) {
        Expression value = LocalTypes.initialExpression(item);
        return value.isLiteralExpr() && !value.isNullLiteralExpr() || value.isObjectCreationExpr()
                || value.isClassExpr() || value.isThisExpr() || value.isLambdaExpr() || value.isMethodReferenceExpr();
    }

    /** Arrays.asList допускает set и replaceAll. Любая передача ссылки за пределы чтения отменяет гарантию. */
    public static boolean onlyRead(Expression source, MethodCallExpr factory) {
        VariableDeclarator local = LocalTypes.stableLocal(source).orElse(null);
        if (local == null || local.getInitializer().map(Nodes::unwrap).orElse(null) != factory) {
            return false;
        }
        Node scope = Nodes.localBindingScope(local).orElse(null);
        return scope != null && scope.findFirst(NameExpr.class, name ->
                name.getNameAsString().equals(local.getNameAsString())
                        && LocalTypes.findDeclaration(name).orElse(null) == local && !opensStream(name)).isEmpty();
    }

    public static boolean opensStream(NameExpr name) {
        return name.getParentNode().orElse(null) instanceof MethodCallExpr call && call.getScope().orElse(null) == name
                && (call.getNameAsString().equals("stream") || call.getNameAsString().equals("parallelStream"));
    }
}
