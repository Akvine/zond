package ru.akvine.zond.rules.support.metrics;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Теги могут прийти парами строк, через Tags, Tag или список. Неизвестный Iterable не считаем одной строкой. */
public final class MetricTags {
    public record Attribute(String key, Expression value) {
    }

    private final List<Attribute> attributes = new ArrayList<>();
    private boolean complete = true;
    private Node unpaired;
    private int visited;

    public List<Attribute> attributes() {
        if (attributes.size() < 2) {
            return List.copyOf(attributes);
        }
        Set<String> used = new HashSet<>();
        List<Attribute> effective = new ArrayList<>();
        for (Attribute attribute : attributes.reversed()) {
            if (attribute.key() == null || used.add(attribute.key())) {
                effective.add(attribute);
            }
        }
        return List.copyOf(effective.reversed());
    }

    public Optional<Node> unpaired() {
        return Optional.ofNullable(unpaired);
    }

    public Optional<Set<String>> keys() {
        if (!complete || unpaired != null) {
            return Optional.empty();
        }
        Set<String> names = new HashSet<>();
        for (Attribute attribute : attributes) {
            if (attribute.key() == null) {
                return Optional.empty();
            }
            names.add(attribute.key());
        }
        return Optional.of(Set.copyOf(names));
    }

    public Optional<Map<String, String>> constants() {
        if (!complete || unpaired != null) {
            return Optional.empty();
        }
        Map<String, String> result = new TreeMap<>();
        for (Attribute attribute : attributes()) {
            String text = MetricTypes.literal(attribute.value());
            if (attribute.key() == null || text == null) {
                return Optional.empty();
            }
            result.put(attribute.key(), text);
        }
        return Optional.of(Map.copyOf(result));
    }

    public void add(List<Expression> values) {
        add(values, 0);
    }

    private void add(List<Expression> values, int depth) {
        if (depth > 10 || ++visited > 96) {
            complete = false;
            return;
        }
        if (values.isEmpty()) {
            return;
        }
        if (values.size() == 1) {
            Expression first = LocalTypes.initialExpression(values.getFirst());
            if (first.isArrayCreationExpr() && first.asArrayCreationExpr().getInitializer().isPresent()) {
                add(first.asArrayCreationExpr().getInitializer().get().getValues(), depth + 1);
            } else if (first.isArrayInitializerExpr()) {
                add(first.asArrayInitializerExpr().getValues(), depth + 1);
            } else if (first instanceof MethodCallExpr call && structured(call, depth)) {
                return;
            } else if (string(values.getFirst())) {
                unpaired = first;
            } else {
                complete = false;
            }
            return;
        }
        if (values.stream().allMatch(value -> LocalTypes.initialExpression(value) instanceof MethodCallExpr call
                && factory(call, "Tag"))) {
            values.forEach(value -> add(List.of(value), depth + 1));
            return;
        }
        if (values.size() % 2 != 0) {
            if (values.stream().allMatch(this::string)) {
                unpaired = values.getLast();
            }
            complete = false;
            return;
        }
        for (int i = 0; i < values.size(); i += 2) {
            attributes.add(new Attribute(MetricTypes.literal(values.get(i)), values.get(i + 1)));
        }
    }

    private boolean structured(MethodCallExpr call, int depth) {
        if (factory(call, "Tag") || factory(call, "Tags")) {
            add(call.getArguments(), depth + 1);
            return true;
        }
        if (Evidence.named(call, "and") && call.getScope().filter(MetricTypes::tags).isPresent()) {
            add(List.of(call.getScope().get()), depth + 1);
            add(call.getArguments(), depth + 1);
            return true;
        }
        if (Evidence.named(call, "of", "asList", "singletonList", "singleton", "emptyList")
                && Set.of("List", "Set", "Arrays", "Collections", "java.util.List", "java.util.Set",
                "java.util.Arrays", "java.util.Collections").contains(Evidence.receiver(call))) {
            for (Expression argument : call.getArguments()) {
                add(List.of(argument), depth + 1);
            }
            return true;
        }
        return false;
    }

    private boolean factory(MethodCallExpr call, String owner) {
        return Evidence.named(call, "of", "empty")
                && call.getScope().filter(scope -> MetricTypes.owner(scope, owner)).isPresent();
    }

    private boolean string(Expression expression) {
        return MetricTypes.literal(expression) != null || LocalTypes.typeOf(expression).filter("String"::equals).isPresent();
    }
}
