package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.Sequence.Kind.*;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Точный снимок малой коллекции. Неизвестный ключ передаёт управление обычному сбросу эффектов. */
final class Containers {
    private static final Set<String> BULK = Set.of("putAll", "addAll", "removeAll", "retainAll", "containsAll");
    public record Result(FlowValue value, Sequence next, boolean modified) {}

    private static Result read(FlowValue value) {
        return new Result(value, null, false);
    }

    private static FlowValue number(int i) {
        return FlowValue.number(i, i);
    }

    private static String key(Expression e, FlowValue value) {
        if (e.isStringLiteralExpr()) {
            return "string:" + e.asStringLiteralExpr().asString();
        }
        if (e.isIntegerLiteralExpr()) {
            return "int:" + e.asIntegerLiteralExpr().asNumber().intValue();
        }
        if (e.isLongLiteralExpr()) {
            return "long:" + e.asLongLiteralExpr().asNumber().longValue();
        }
        if (e.isBooleanLiteralExpr()) {
            return "boolean:" + e;
        }
        if (e.isNullLiteralExpr() || value.isNull()) {
            return "null";
        }
        String s = SequenceOps.text(value);
        return s == null ? null : "string:" + s;
    }

    public static Sequence singleton(MethodCallExpr call, List<FlowValue> args, Sequence.Kind kind) {
        String key = key(call.getArgument(0), args.getFirst());
        List<String> keys = key == null ? List.of() : List.of(key);
        return new Sequence(kind, List.of(args.getLast()), keys);
    }

    public static Sequence factory(MethodCallExpr call, List<FlowValue> args) {
        boolean map = call.getScope().orElseThrow().toString().endsWith("Map");
        int step = map ? 2 : 1;
        if (args.size() % step != 0 || args.size() > Sequence.LIMIT * step) {
            return null;
        }
        ArrayList<String> keys = new ArrayList<String>();
        ArrayList<FlowValue> values = new ArrayList<FlowValue>();
        for (int i = 0; i < args.size(); i += step) {
            String key = key(call.getArgument(i), args.get(i));
            if (key == null
                    || keys.contains(key)
                    || key.equals("null")
                    || args.get(i + step - 1).isNull()) {
                return null;
            }
            keys.add(key);
            values.add(args.get(i + step - 1));
        }
        return new Sequence(map ? MAP : SET, values, keys);
    }

    public static Sequence construct(String type, Sequence original) {
        return switch (type) {
            case "ArrayList", "LinkedList", "Vector" -> original.kind() == LIST
                    ? new Sequence(LIST, original.values()) : null;
            case "HashMap", "LinkedHashMap" -> original.kind() == MAP ? original : null;
            case "HashSet", "LinkedHashSet" -> asSet(original);
            default -> null;
        };
    }

    public static Sequence asSet(Sequence original) {
        if (original.kind() == SET) {
            return original;
        }
        if (original.kind() != LIST) {
            return null;
        }
        List<String> keys = new ArrayList<>();
        List<FlowValue> values = new ArrayList<>();
        for (FlowValue element : original.values()) {
            String text = SequenceOps.text(element);
            if (text == null && !element.isNull()) {
                // По одному числовому диапазону нельзя отличить Integer, Byte или Character.
                return null;
            }
            String key = element.isNull() ? "null" : "string:" + text;
            if (!keys.contains(key)) {
                keys.add(key);
                values.add(element);
            }
        }
        return new Sequence(SET, values, keys);
    }

    public static boolean isBulkOperation(String operation) {
        return BULK.contains(operation);
    }

    // Снимки неизменяемы. Изменяем копию получателя, включая случай xs.addAll(xs).
    public static Result applyBulk(Sequence source, String operation, Sequence other) {
        if (source.kind() == SET && other != null) {
            other = asSet(other);
        }
        if (other == null || source.kind() == QUEUE || source.kind() != other.kind()) {
            return null;
        }
        int size = source.values().size();
        if (source.kind() == LIST) {
            if (!operation.equals("addAll") || size + other.values().size() > Sequence.LIMIT) {
                return null;
            }
            List<FlowValue> combined = new ArrayList<>(source.values());
            combined.addAll(other.values());
            return new Result(number(combined.size() == size ? 0 : 1), source.replacing(combined), true);
        }
        if (source.keys().size() != size || other.keys().size() != other.values().size()
                || source.keys().stream().anyMatch(StableKeys::symbolic)
                || other.keys().stream().anyMatch(StableKeys::symbolic)) {
            return null;
        }
        if (source.kind() == SET && operation.equals("containsAll")) {
            return read(number(source.keys().containsAll(other.keys()) ? 1 : 0));
        }
        List<String> keys = new ArrayList<>(source.keys());
        List<FlowValue> values = new ArrayList<>(source.values());
        if (source.kind() == MAP && operation.equals("putAll")
                || source.kind() == SET && operation.equals("addAll")) {
            for (int i = 0; i < other.keys().size(); i++) {
                String key = other.keys().get(i);
                int present = keys.indexOf(key);
                if (present < 0) {
                    if (keys.size() >= Sequence.LIMIT) {
                        return null;
                    }
                    keys.add(key);
                    values.add(other.values().get(i));
                } else if (source.kind() == MAP) {
                    values.set(present, other.values().get(i));
                }
            }
        } else if (source.kind() == SET && (operation.equals("removeAll") || operation.equals("retainAll"))) {
            boolean removeMatches = operation.equals("removeAll");
            for (int i = keys.size() - 1; i >= 0; i--) {
                if (other.keys().contains(keys.get(i)) == removeMatches) {
                    keys.remove(i);
                    values.remove(i);
                }
            }
        } else {
            return null;
        }
        FlowValue answer = source.kind() == MAP ? FlowValue.unknown() : number(keys.size() == size ? 0 : 1);
        return new Result(answer, new Sequence(source.kind(), values, keys), true);
    }

    public static Result apply(Sequence source, MethodCallExpr call, List<FlowValue> args) {
        Sequence.Kind kind = source.kind();
        String op = call.getNameAsString();
        int n = source.values().size();
        if (args.isEmpty()) {
            return switch (op) {
                case "size" -> read(number(n));
                case "isEmpty" -> read(number(n == 0 ? 1 : 0));
                case "clear" -> new Result(FlowValue.unknown(), source.replacing(List.of()), true);
                default -> null;
            };
        }
        FlowValue first = args.getFirst();
        if (kind == LIST) {
            if (op.equals("add") && args.size() == 1 && n < Sequence.LIMIT) {
                ArrayList<FlowValue> values = new ArrayList<>(source.values());
                values.add(first);
                return new Result(number(1), source.replacing(values), true);
            }
            if (op.equals("add") && args.size() == 2 && n < Sequence.LIMIT
                    && first.isConstant() && !first.range().wide() && first.min() >= 0 && first.min() <= n) {
                List<FlowValue> values = new ArrayList<>(source.values());
                values.add((int) first.min(), args.getLast());
                return new Result(FlowValue.unknown(), source.replacing(values), true);
            }
            if (!first.isConstant()
                    || first.min() < 0
                    || first.min() >= n
                    || first.range().wide()) {
                return null;
            }
            int slot = (int) first.min();
            ArrayList<FlowValue> values = new ArrayList<>(source.values());
            if (op.equals("set") && args.size() == 2) {
                values.set(slot, args.get(1));
            } else if (op.equals("remove")
                    && args.size() == 1
                    && call.getArgument(0).isIntegerLiteralExpr()) {
                values.remove(slot);
            } else {
                return null;
            }
            return new Result(source.values().get(slot), source.replacing(values), true);
        }
        if (kind == QUEUE || source.keys().size() != n) {
            return null;
        }
        String key = key(call.getArgument(0), first);
        if (key == null) {
            key = StableKeys.of(call.getArgument(0));
        }
        if (key == null || n != 0 && !source.keys().contains(key)
                && (StableKeys.symbolic(key) || StableKeys.symbolic(source.keys().getFirst()))) {
            return null;
        }
        int idx = source.keys().indexOf(key);
        boolean found = idx >= 0;
        FlowValue old = found ? source.values().get(idx) : FlowValue.nullValue("ключ отсутствует", call);
        if (kind == MAP && op.equals("get") && args.size() == 1) {
            return read(old);
        }
        if (kind == MAP && op.equals("getOrDefault") && args.size() == 2) {
            return read(found ? old : args.get(1));
        }
        if (op.equals(kind == SET ? "contains" : "containsKey") && args.size() == 1) {
            return read(number(found ? 1 : 0));
        }
        if (kind == MAP && args.size() == 2 && op.equals("putIfAbsent")) {
            if (found && old.isNotNull()) {
                return read(old);
            }
            if (!old.isNull()) {
                return null;
            }
            op = "put";
        }
        if (kind == MAP && args.size() == 2 && op.equals("replace")) {
            if (!found) {
                return read(old);
            }
            op = "put";
        }
        ArrayList<String> keys = new ArrayList<>(source.keys());
        ArrayList<FlowValue> values = new ArrayList<>(source.values());
        if (op.equals("remove") && args.size() == 1) {
            if (found) {
                keys.remove(idx);
                values.remove(idx);
            }
            return new Result(kind == SET ? number(found ? 1 : 0) : old, new Sequence(kind, values, keys), true);
        }
        if (!(kind == SET && op.equals("add") && args.size() == 1
                        || kind == MAP && op.equals("put") && args.size() == 2)
                || !found && n >= Sequence.LIMIT) {
            return null;
        }
        if (!found) {
            keys.add(key);
            values.add(args.getLast());
        } else if (kind == MAP) {
            values.set(idx, args.getLast());
        }
        return new Result(kind == SET ? number(found ? 0 : 1) : old, new Sequence(kind, values, keys), true);
    }
}
