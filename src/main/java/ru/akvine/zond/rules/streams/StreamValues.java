package ru.akvine.zond.rules.streams;

import ru.akvine.zond.rules.support.ErasedParameter;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.KeyConstants;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Верхнее множество возможных элементов. Если остался фильтр, наличие повтора ещё не обязательно. */
public record StreamValues(List<Object> values, boolean complete, boolean ordered) {
    public enum Equality {
        DISTINCT,
        REPEATED,
        UNKNOWN
    }

    public static StreamValues of(FactoryInputs inputs, String primitive) {
        if (inputs == null || inputs.values().size() > FactoryInputs.LIMIT) {
            return null;
        }
        List<Object> values = new ArrayList<>(inputs.values().size());
        for (int i = 0; i < inputs.values().size(); i++) {
            Object value = inputs.key(i);
            if (value == null || value instanceof KeyConstants.Reference) {
                return null;
            }
            values.add(FactoryInputs.convert(value, primitive));
        }
        return new StreamValues(values, true, true);
    }

    public StreamValues unordered() {
        return new StreamValues(values, complete, false);
    }

    public StreamValues filtered() {
        return new StreamValues(values, false, ordered);
    }

    public StreamValues subrange(long start, long end) {
        if (start < 0 || end < start || !complete || !ordered) {
            return filtered();
        }
        int first = (int) Math.min(start, values.size());
        int limit = (int) Math.min(end, values.size());
        return new StreamValues(values.subList(first, limit), true, true);
    }

    public StreamValues concat(StreamValues other) {
        if (other == null || values.size() + other.values.size() > FactoryInputs.LIMIT) {
            return null;
        }
        List<Object> combined = new ArrayList<>(values);
        combined.addAll(other.values());
        return new StreamValues(combined, complete && other.complete, ordered && other.ordered);
    }

    public StreamValues convert(String conversion) {
        if (conversion.isEmpty()) {
            return this;
        }
        List<Object> mapped = new ArrayList<>(values.size());
        for (Object value : values) {
            if (value instanceof ErasedParameter || value instanceof KeyConstants.EnumValue) {
                return null;
            }
            if (!conversion.equals("String") && !(value instanceof Number) && !(value instanceof Character)) {
                return null;
            }
            mapped.add(conversion.equals("String") ? String.valueOf(value) : FactoryInputs.convert(value, conversion));
        }
        return new StreamValues(mapped, complete, ordered);
    }

    public StreamValues distinct() {
        return new StreamValues(new ArrayList<>(new LinkedHashSet<>(values)), complete, ordered);
    }

    public Equality equality() {
        Set<Object> keys = new LinkedHashSet<>();
        for (Object key : values) {
            if (!keys.add(key)) {
                return complete ? Equality.REPEATED : Equality.UNKNOWN;
            }
        }
        return Equality.DISTINCT;
    }
}
