package ru.akvine.zond.rules.flow;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Факты об аргументах, символьный результат, изменения объектов и выходы через исключения.
 * Отсутствие записи об аргументе означает, что он не менялся. Пустая карта свойств означает
 * возможное изменение без гарантии нового значения.
 */
public record MethodContract(Map<Integer, IntegralRange> whenTrue, Map<Integer, IntegralRange> whenFalse,
                             Map<Integer, Map<String, FlowValue>> writes, SymbolicSummary symbolic,
                             Map<String, FlowValue> receiverWrites, List<ExceptionalExit> exceptions, Sequence sequence,
                             Set<Integer> closedParameters) {
    public record ExceptionalExit(String type, Map<Integer, IntegralRange> bounds,
                           Map<Integer, Map<String, FlowValue>> writes, Map<String, FlowValue> receiver) {}

    public MethodContract(Map<Integer, IntegralRange> whenTrue, Map<Integer, IntegralRange> whenFalse,
                          Map<Integer, Map<String, FlowValue>> writes) {
        this(whenTrue, whenFalse, writes, SymbolicSummary.UNKNOWN, Map.of(), List.of(), null);
    }

    public MethodContract(Map<Integer, IntegralRange> whenTrue, Map<Integer, IntegralRange> whenFalse,
                          Map<Integer, Map<String, FlowValue>> writes, SymbolicSummary symbolic,
                          Map<String, FlowValue> receiverWrites, List<ExceptionalExit> exceptions, Sequence sequence) {
        this(whenTrue, whenFalse, writes, symbolic, receiverWrites, exceptions, sequence, Set.of());
    }

    public static final MethodContract EMPTY = new MethodContract(Map.of(), Map.of(), Map.of());

    public Map<Integer, IntegralRange> bounds(boolean result) {
        return result ? whenTrue : whenFalse;
    }
}
