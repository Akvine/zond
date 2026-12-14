package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.Sequence.Kind.*;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.List;

/** Точный снимок малой коллекции. Неизвестный ключ передаёт управление обычному сбросу эффектов. */
final class Containers {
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
        if (e.isNullLiteralExpr()) {
            return "null";
        }
        String s = SequenceOps.text(value);
        return s == null ? null : "string:" + s;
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

    public static Result apply(Sequence source, MethodCallExpr call, List<FlowValue> args) {
        Sequence.Kind kind = source.kind();
        String op = call.getNameAsString();
        int n = source.values().size();
        if (args.isEmpty()) {
            return switch (op) {
                case "size" -> read(number(n));
                case "isEmpty" -> read(number(n == 0 ? 1 : 0));
                case "clear" -> new Result(FlowValue.unknown(), new Sequence(kind, List.of()), true);
                default -> null;
            };
        }
        FlowValue first = args.getFirst();
        if (kind == LIST) {
            if (op.equals("add") && args.size() == 1 && n < Sequence.LIMIT) {
                ArrayList<FlowValue> values = new ArrayList<>(source.values());
                values.add(first);
                return new Result(number(1), new Sequence(LIST, values), true);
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
            return new Result(source.values().get(slot), new Sequence(LIST, values), true);
        }
        if (source.keys().size() != n) {
            return null;
        }
        String key = key(call.getArgument(0), first);
        if (key == null) {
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
