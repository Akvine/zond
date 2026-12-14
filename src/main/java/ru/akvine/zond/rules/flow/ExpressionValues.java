package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;

import java.util.IdentityHashMap;
import java.util.Objects;

/**
 * Промежуточные значения одного запуска интерпретатора. Сравнение по ссылке
 * различает одинаковые по тексту выражения в разных точках программы.
 * Для отсутствующего или единственного значения таблица не выделяется.
 */
public final class ExpressionValues<K extends Expression, V> {
    private K singleKey;
    private V singleValue;
    private IdentityHashMap<K, V> entries;

    public V get(K expression) {
        if (entries != null) {
            return entries.get(expression);
        }
        return singleKey == expression ? singleValue : null;
    }

    public void put(K expression, V value) {
        Objects.requireNonNull(expression, "expression");
        if (value == null) {
            remove(expression);
            return;
        }
        if (entries == null) {
            if (singleKey == null || singleKey == expression) {
                singleKey = expression;
                singleValue = value;
                return;
            }
            entries = new IdentityHashMap<>(4);
            entries.put(singleKey, singleValue);
            singleKey = null;
            singleValue = null;
        }
        entries.put(expression, value);
    }

    public void remove(K expression) {
        if (entries != null) {
            entries.remove(expression);
        } else if (singleKey == expression) {
            singleKey = null;
            singleValue = null;
        }
    }
}
