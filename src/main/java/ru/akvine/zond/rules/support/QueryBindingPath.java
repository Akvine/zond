package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;

import java.util.Optional;
import java.util.OptionalInt;

/** Достижимость вызова и вычисление ключа используют одно и то же условие сборки запроса. */
public record QueryBindingPath(QueryVariants engine, QueryFragments.Variant variant) {
    public static QueryBindingPath any() {
        return new QueryBindingPath(new QueryVariants(), new QueryFragments.Variant("", 0, 0));
    }

    public boolean test(Node node) {
        return engine.feasible(variant, node);
    }

    public Optional<String> key(Expression expression) {
        return engine.parameters().name(expression, variant);
    }

    public Optional<Long> position(Expression expression) {
        return engine.parameters().position(expression, variant);
    }

    public OptionalInt length(Expression expression) {
        return engine.parameters().length(expression, variant);
    }
}
