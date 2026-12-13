package ru.akvine.zond.rules.flow;

import java.util.Map;

/**
 * Факты о входных аргументах при разных ответах метода и изменения объектов на нормальных выходах.
 * Отсутствие записи об аргументе означает, что он не менялся. Пустая карта свойств означает
 * возможное изменение без гарантии нового значения.
 */
public record MethodContract(Map<Integer, IntegralRange> whenTrue, Map<Integer, IntegralRange> whenFalse,
                             Map<Integer, Map<String, FlowValue>> writes) {
    public static final MethodContract EMPTY = new MethodContract(Map.of(), Map.of(), Map.of());

    public Map<Integer, IntegralRange> bounds(boolean result) {
        return result ? whenTrue : whenFalse;
    }
}
