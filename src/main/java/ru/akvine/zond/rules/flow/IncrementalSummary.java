package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.IntSupplier;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.rules.support.Nodes;

/** Только чистые статические методы без аргументов. Ключ включает все фактически выбранные тела. */
final class IncrementalSummary {
    private record Plan(String key, IntSupplier value) {}

    private final MethodStore store;
    private final Function<MethodCallExpr, Optional<MethodDeclaration>> lookup;
    private final Map<MethodDeclaration, Plan> plans = new IdentityHashMap<>();
    private final Set<MethodDeclaration> visiting = Collections.newSetFromMap(new IdentityHashMap<>());

    public IncrementalSummary(MethodStore store, Function<MethodCallExpr, Optional<MethodDeclaration>> lookup) {
        this.store = store;
        this.lookup = lookup;
    }

    public FlowSummary reuse(MethodDeclaration method) {
        Plan plan = plan(method);
        if (plan == null) {
            return null;
        }
        int n = plan.value.getAsInt();
        return new FlowSummary(
                FlowValue.number(n, n), Set.of(), Set.of(), false, false, Map.of(), Set.of(), Map.of(), null);
    }

    private Plan plan(MethodDeclaration method) {
        if (plans.containsKey(method)) {
            return plans.get(method);
        }
        if (visiting.size() >= 24
                || !method.isStatic()
                || method.isSynchronized()
                || !method.getTypeAsString().equals("int")
                || !method.getParameters().isEmpty()
                || !method.getAnnotations().isEmpty()
                || method.getBody().isEmpty()
                || method.getBody().get().getStatements().size() != 1
                || !method.getBody().get().getStatement(0).isReturnStmt()
                || !visiting.add(method)) {
            return null;
        }
        try {
            Plan body = method.getBody()
                    .get()
                    .getStatement(0)
                    .asReturnStmt()
                    .getExpression()
                    .map(e -> read(e, 0))
                    .orElse(null);
            if (body == null) {
                return null;
            }
            String key = MethodStore.hash("pure-int\n" + method.getSignature() + "\n" + body.key);
            IncrementalSummary.Plan result = new Plan(key, new IntSupplier() {
                Integer value;

                public int getAsInt() {
                    if (value == null) {
                        value = store.get(key, body.value);
                    }
                    return value;
                }
            });
            plans.put(method, result);
            return result;
        } finally {
            visiting.remove(method);
        }
    }

    private Plan read(Expression raw, int depth) {
        if (depth > 20) {
            return null;
        }
        Expression e = Nodes.unwrap(raw);
        if (e instanceof IntegerLiteralExpr i) {
            return new Plan(i.toString(), () -> i.asNumber().intValue());
        }
        if (e instanceof MethodCallExpr call
                && call.getArguments().isEmpty()
                && call.getScope().map(s -> s.isNameExpr() || s.isThisExpr()).orElse(true)) {
            return lookup.apply(call).map(this::plan).orElse(null);
        }
        if (!(e instanceof BinaryExpr binary)) {
            return null;
        }
        IncrementalSummary.Plan l = read(binary.getLeft(), depth + 1);
        IncrementalSummary.Plan r = read(binary.getRight(), depth + 1);
        if (l == null || r == null) {
            return null;
        }
        java.util.function.IntBinaryOperator operation =
                switch (binary.getOperator()) {
                    case PLUS -> Integer::sum;
                    case MINUS -> (a, b) -> a - b;
                    case MULTIPLY -> (a, b) -> a * b;
                    case BINARY_AND -> (a, b) -> a & b;
                    case BINARY_OR -> (a, b) -> a | b;
                    case XOR -> (a, b) -> a ^ b;
                    default -> null;
                };
        return operation == null
                ? null
                : new Plan(
                        MethodStore.hash(l.key + " " + binary.getOperator() + " " + r.key),
                        () -> operation.applyAsInt(l.value.getAsInt(), r.value.getAsInt()));
    }
}
