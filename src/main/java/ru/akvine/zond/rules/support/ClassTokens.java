package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.List;

/** Различает известное значение ключа Class и верхнюю границу вида Class&lt;? extends Task&gt;. */
public final class ClassTokens {
    private static final String MAP = "java.util.Map";
    private static final int MAX_ENTRIES = 64;

    private ClassTokens() {
    }

    /** Конкретный литерал нужен для выбора регистрации и её жизненного цикла. */
    public static ClassOrInterfaceType literal(Expression token) {
        Expression value = initializer(token);
        if (value instanceof MethodCallExpr get && get.getNameAsString().equals("get")
                && get.getArguments().size() == 1 && get.getScope().isPresent()
                && initializer(get.getScope().get()) instanceof MethodCallExpr registry) {
            return lookup(registry, get.getArgument(0));
        }
        return asLiteral(value);
    }

    /** Граница достаточна только для поиска объявлений. У разных реализаций могут быть разные области видимости. */
    public static ClassOrInterfaceType bound(Expression token) {
        Type declared = LibraryTypes.declared(Nodes.unwrap(token)).orElse(null);
        if (declared == null || !LibraryTypes.isType(declared, "java.lang.Class")) {
            return null;
        }
        Type argument = LibraryTypes.argument(declared, 0).orElse(null);
        if (argument != null && argument.isWildcardType()) {
            argument = argument.asWildcardType().getExtendedType().orElse(null);
        }
        return argument instanceof ClassOrInterfaceType type ? type : null;
    }

    private static ClassOrInterfaceType asLiteral(Expression value) {
        return value instanceof ClassExpr literal && literal.getType() instanceof ClassOrInterfaceType type ? type : null;
    }

    private static Expression initializer(Expression token) {
        Expression value = LocalTypes.initialExpression(token);
        if (LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()) {
            return variable.getInitializer().map(Nodes::unwrap).orElse(value);
        }
        return value;
    }

    private static ClassOrInterfaceType lookup(MethodCallExpr registry, Expression key) {
        Object expected = ConstantValues.evaluate(key).orElse(null);
        ClassOrInterfaceType choice = null;
        for (Entry entry : entries(registry)) {
            Object actual = expected == null ? null : ConstantValues.evaluate(entry.key()).orElse(null);
            if (actual != null && actual.getClass() == expected.getClass() && !actual.equals(expected)) {
                continue;
            }
            ClassOrInterfaceType candidate = asLiteral(Nodes.unwrap(entry.value()));
            if (candidate == null || choice != null && !choice.equals(candidate)) {
                return null;
            }
            choice = candidate;
        }
        return choice;
    }

    private static List<Entry> entries(MethodCallExpr registry) {
        int count = registry.getArguments().size();
        if (count == 0 || count > MAX_ENTRIES) {
            return List.of();
        }
        if (registry.getNameAsString().equals("singletonMap") && count == 2
                && LibrarySymbols.qualified(registry, "java.util.Collections")) {
            return List.of(new Entry(registry.getArgument(0), registry.getArgument(1)));
        }
        if (!LibrarySymbols.qualified(registry, MAP)) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>();
        if (registry.getNameAsString().equals("of") && count % 2 == 0 && count <= 20) {
            for (int i = 0; i < count; i += 2) {
                entries.add(new Entry(registry.getArgument(i), registry.getArgument(i + 1)));
            }
        } else if (registry.getNameAsString().equals("ofEntries")) {
            for (Expression item : registry.getArguments()) {
                if (!(Nodes.unwrap(item) instanceof MethodCallExpr pair) || !pair.getNameAsString().equals("entry")
                        || pair.getArguments().size() != 2 || !LibrarySymbols.qualified(pair, MAP)) {
                    return List.of();
                }
                entries.add(new Entry(pair.getArgument(0), pair.getArgument(1)));
            }
        }
        return entries;
    }

    public record Entry(Expression key, Expression value) {
    }
}
