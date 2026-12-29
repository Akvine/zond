package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Фабрики JDK проверяют равенство элементов Set и ключей Map, значения Map могут повторяться. */
public record FactoryDuplicates(String factory, boolean elements, boolean spread, int first, int second, boolean reference) {
    public static FactoryDuplicates find(MethodCallExpr factory) {
        String name = factory.getNameAsString();
        int count = factory.getArguments().size();
        if (count == 0 || count > FactoryInputs.LIMIT || !name.equals("of") && !name.equals("ofEntries")) {
            return null;
        }
        boolean set = name.equals("of") && LibrarySymbols.on(factory, "java.util.Set");
        if (!set && !LibrarySymbols.on(factory, "java.util.Map")) {
            return null;
        }
        boolean entries = name.equals("ofEntries");
        int step = set || entries ? 1 : 2;
        if (step == 2 && (count < 4 || count > 20 || count % 2 != 0)) {
            return null;
        }
        FactoryInputs inputs = FactoryInputs.arguments(factory);
        List<Expression> values = inputs.values();
        if (values.size() < 2 || values.stream().anyMatch(FactoryDuplicates::nullValue)) {
            return null;
        }
        Map<Object, Integer> seen = new HashMap<>();
        FactoryDuplicates result = null;
        for (int index = 0; index < values.size(); index += step) {
            Object key;
            if (entries) {
                List<Expression> fields = entry(values.get(index));
                if (fields == null) {
                    continue;
                }
                if (nullValue(fields.getFirst()) || nullValue(fields.getLast())) {
                    return null;
                }
                key = KeyConstants.value(fields.getFirst());
            } else {
                key = inputs.key(index);
            }
            if (key == null || result != null) {
                continue;
            }
            Integer first = seen.putIfAbsent(key, index + 1);
            if (first != null) {
                result = new FactoryDuplicates(set ? "Set.of" : "Map." + name, set, inputs.spread(),
                        first, index + 1, key instanceof KeyConstants.Reference);
            }
        }
        return result;
    }

    public static boolean nullValue(Expression input) {
        Expression current = LocalTypes.initialExpression(input);
        while (current.isCastExpr()) {
            current = Nodes.unwrap(current.asCastExpr().getExpression());
        }
        return current.isNullLiteralExpr();
    }

    public static List<Expression> entry(Expression input) {
        Expression current = ConstantOperations.stableSource(input);
        if (current instanceof MethodCallExpr call && call.getNameAsString().equals("entry")
                && call.getArguments().size() == 2 && LibrarySymbols.on(call, "java.util.Map")) {
            return call.getArguments();
        }
        if (current instanceof ObjectCreationExpr created && created.getArguments().size() == 2
                && created.getAnonymousClassBody().isEmpty()) {
            String name = created.getType().getNameAsString();
            if ((name.equals("SimpleEntry") || name.equals("SimpleImmutableEntry"))
                    && (LibraryTypes.isType(created.getType(), "java.util.AbstractMap." + name)
                    || created.getType().getNameWithScope().equals("AbstractMap." + name)
                    && LibraryTypes.imported(created, "java.util.AbstractMap", "AbstractMap"))) {
                return created.getArguments();
            }
        }
        return null;
    }
}
