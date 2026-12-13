package ru.akvine.zond.rules.flow;

import java.util.List;

/** Точные элементы коротких последовательностей. Неизвестная последовательность обозначается null. */
record Sequence(Kind kind, List<FlowValue> values) {
    enum Kind { LIST, SET, STRINGS, STREAM, UNORDERED_STREAM, OPTIONAL, FUTURE, MONO, FLUX }
    static final int LIMIT = 16;

    Sequence {
        values = List.copyOf(values);
    }

    boolean collection() {
        return kind == Kind.LIST || kind == Kind.SET;
    }
}
