package ru.akvine.zond.rules.flow;

import java.util.List;

/** Точные элементы коротких последовательностей. Неизвестная последовательность обозначается null. */
public record Sequence(Kind kind, List<FlowValue> values, List<String> keys, QueueShape queue, boolean parallel) {
    public enum Kind { LIST, QUEUE, SET, MAP, STRINGS, STREAM, UNORDERED_STREAM, OPTIONAL, PRIMITIVE_OPTIONAL, FUTURE, MONO, FLUX }
    public static final int LIMIT = 32;

    public Sequence(Kind kind, List<FlowValue> values) {
        this(kind, values, List.of());
    }

    public Sequence(Kind kind, List<FlowValue> values, List<String> keys) {
        this(kind, values, keys, null);
    }

    public Sequence(Kind kind, List<FlowValue> values, List<String> keys, QueueShape queue) {
        this(kind, values, keys, queue, false);
    }

    public Sequence withParallel(boolean enabled) {
        return enabled == parallel ? this : new Sequence(kind, values, keys, queue, enabled);
    }

    public Sequence replacing(List<FlowValue> elements) {
        return new Sequence(kind, elements, List.of(), queue, parallel);
    }

    public boolean unordered() {
        return kind == Kind.SET || queue != null && queue.priority();
    }

    public Sequence {
        values = List.copyOf(values);
        keys = List.copyOf(keys);
    }

    public boolean optional() {
        return kind == Kind.OPTIONAL || kind == Kind.PRIMITIVE_OPTIONAL;
    }

    public boolean stream() {
        return kind == Kind.STREAM || kind == Kind.UNORDERED_STREAM;
    }

    public boolean selectsNull(String operation) {
        if (!stream() || values.isEmpty()) {
            return false;
        }
        if (operation.equals("findFirst") && kind == Kind.STREAM) {
            return values.getFirst().isNull();
        }
        return (operation.equals("findFirst") || operation.equals("findAny"))
                && values.stream().allMatch(FlowValue::isNull);
    }

    public boolean collection() {
        return kind == Kind.LIST || kind == Kind.SET || kind == Kind.QUEUE;
    }
}
