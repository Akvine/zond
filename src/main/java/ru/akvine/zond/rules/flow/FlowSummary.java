package ru.akvine.zond.rules.flow;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Сводка метода: то, что нужно знать в месте его вызова, чтобы не разбирать тело заново
 *
 * @param returned            что известно о возвращаемом значении
 * @param dereferencedParams  номера параметров, к которым метод обращается без проверки на null
 * @param nonNullAfterCall    номера параметров, которые точно не null, если метод вернул управление:
 *                            он проверил параметр и бросил исключение либо обратился к нему
 * @param neverReturns        метод всегда завершается исключением
 * @param mutatesFields       метод меняет поля своего объекта либо вызывает метод, который их меняет:
 *                            после вызова о полях ничего не известно
 * @param resultForNullParam  для методов-проверок: что вернет метод, если параметр равен null.
 *                            isBlank(null) == true означает, что после !isBlank(x) значение x не null
 * @param nonNullIfArgument   номера параметров, при непустом значении которых метод null не вернет:
 *                            getString(key, def) возвращает null, только если null передали в def
 * @param boundsAfterCall     диапазоны неизменённых аргументов на всех нормальных выходах
 * @param contract            ограничения по результату и записи в объекты, null для неизвестного тела
 */
public record FlowSummary(
        FlowValue returned,
        Set<Integer> dereferencedParams,
        Set<Integer> nonNullAfterCall,
        boolean neverReturns,
        boolean mutatesFields,
        Map<Integer, Boolean> resultForNullParam,
        Set<Integer> nonNullIfArgument,
        Map<Integer, IntegralRange> boundsAfterCall,
        MethodContract contract) {

    /**
     * Сводка метода, о котором ничего не известно: рекурсивного либо без тела
     */
    public static FlowSummary unknown() {
        return new FlowSummary(
                FlowValue.unknown(), Set.of(), Set.of(), false, true, Map.of(), Set.of(), Map.of(), null);
    }

    /** Известные записи делают повторный вызов непригодным для переноса проверки значения. */
    public boolean changesObjects() {
        return contract != null && (mutatesFields || !contract.writes().isEmpty());
    }

    // До ожидания Future нельзя переносить в вызывающий поток ни постусловия,
    // ни исключения задачи. Возможные изменения параметров сбрасывают старые факты.
    public FlowSummary scheduled() {
        if (contract == null
                || contract.sequence() == null
                || contract.sequence().kind() != Sequence.Kind.FUTURE) {
            return unknown();
        }
        HashMap<Integer, Map<String, FlowValue>> pending = new java.util.HashMap<Integer, Map<String, FlowValue>>();
        contract.writes().keySet().forEach(index -> pending.put(index, Map.of()));
        MethodContract deferred = new MethodContract(
                Map.of(),
                Map.of(),
                Map.copyOf(pending),
                SymbolicSummary.UNKNOWN,
                Map.of(),
                java.util.List.of(),
                contract.sequence());
        return new FlowSummary(
                FlowValue.notNull("асинхронный результат", null),
                Set.of(),
                Set.of(),
                false,
                true,
                Map.of(),
                Set.of(),
                Map.of(),
                deferred);
    }

    public FlowSummary withReturned(FlowValue value) {
        return new FlowSummary(
                value,
                dereferencedParams,
                nonNullAfterCall,
                neverReturns,
                mutatesFields,
                resultForNullParam,
                nonNullIfArgument,
                boundsAfterCall,
                contract);
    }

    public FlowSummary withResultForNullParam(Map<Integer, Boolean> results) {
        return new FlowSummary(
                returned,
                dereferencedParams,
                nonNullAfterCall,
                neverReturns,
                mutatesFields,
                results,
                nonNullIfArgument,
                boundsAfterCall,
                contract);
    }

    public FlowSummary withNonNullIfArgument(Set<Integer> parameters) {
        return new FlowSummary(
                returned,
                dereferencedParams,
                nonNullAfterCall,
                neverReturns,
                mutatesFields,
                resultForNullParam,
                parameters,
                boundsAfterCall,
                contract);
    }
}
