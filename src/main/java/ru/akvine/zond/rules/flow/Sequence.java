package ru.akvine.zond.rules.flow;

import java.util.List;

/** Точные элементы коротких последовательностей. Неизвестная последовательность обозначается null. */
record Sequence(Kind kind, List<FlowValue> values, List<String> keys) {
    enum Kind { LIST, SET, MAP, STRINGS, STREAM, UNORDERED_STREAM, OPTIONAL, FUTURE, MONO, FLUX }
    static final int LIMIT = 32;

    Sequence(Kind kind, List<FlowValue> values) { this(kind, values, List.of()); }

    Sequence {
        values = List.copyOf(values);
        keys = List.copyOf(keys);
    }

    boolean collection() {
        return kind == Kind.LIST || kind == Kind.SET;
    }
}
