package ru.akvine.zond.rules.flow;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Идентичность объекта отделена от имени ссылки и его текущего состояния. Ветви разделяют
 * неизменяемые снимки. Через неоднозначную ссылку возможна только слабая запись.
 */
final class HeapState {
    private static final int MAX_TARGETS = 6;
    private static final int MAX_PROPERTIES = 32;

    static final class Ref {
        final String type;
        final int parameter;

        Ref(String type, int parameter) {
            this.type = type;
            this.parameter = parameter;
        }
    }

    private record Data(Map<String, FlowValue> properties, Sequence sequence) {
        static final Data EMPTY = new Data(Map.of(), null);

        Data merge(Data other) {
            if (this == other) return this;
            Map<String, FlowValue> common = new HashMap<>();
            properties.forEach((name, value) -> {
                FlowValue right = other.properties.get(name);
                if (right != null) common.put(name, value.join(right));
            });
            return new Data(Map.copyOf(common), Objects.equals(sequence, other.sequence) ? sequence : null);
        }
    }

    private final Map<String, Set<Ref>> points = new HashMap<>();
    private final Map<Ref, Data> objects = new HashMap<>();
    private final Map<Integer, Ref> parameters = new HashMap<>();
    private final Set<Integer> changed = new HashSet<>();

    void adopt(HeapState source) {
        points.clear();
        points.putAll(source.points);
        objects.clear();
        objects.putAll(source.objects);
        parameters.clear();
        parameters.putAll(source.parameters);
        changed.clear();
        changed.addAll(source.changed);
    }

    void allocate(String name, String type, int parameter, Sequence sequence) {
        Ref ref = new Ref(type, parameter);
        points.put(name, Set.of(ref));
        if (sequence != null) objects.put(ref, new Data(Map.of(), sequence));
        if (parameter >= 0) parameters.put(parameter, ref);
    }

    void detach(String name) {
        points.remove(name);
    }

    private Set<Ref> ensure(String name) {
        return points.computeIfAbsent(name, ignored -> Set.of(new Ref(null, -1)));
    }

    void alias(String name, String source) {
        points.put(name, ensure(source));
    }

    Set<String> aliases(String name, boolean definite) {
        Set<Ref> refs = points.get(name);
        if (refs == null || definite && refs.size() != 1) return Set.of(name);
        Set<String> names = new HashSet<>();
        if (refs.size() == 1) {
            Ref ref = refs.iterator().next();
            points.forEach((key, others) -> {
                if ((!definite || others.size() == 1) && others.contains(ref)) names.add(key);
            });
        } else {
            points.forEach((key, others) -> {
                if (!java.util.Collections.disjoint(others, refs)) names.add(key);
            });
        }
        return names;
    }

    String runtimeType(String name) {
        Set<Ref> refs = points.get(name);
        if (refs == null) return null;
        String type = refs.iterator().next().type;
        if (refs.size() == 1) return type;
        return type != null && refs.stream().allMatch(ref -> type.equals(ref.type)) ? type : null;
    }

    Sequence sequence(String name) {
        Set<Ref> refs = points.get(name);
        if (refs == null) return null;
        Sequence value = objects.getOrDefault(refs.iterator().next(), Data.EMPTY).sequence;
        if (refs.size() == 1) return value;
        return value != null && refs.stream().allMatch(ref -> value.equals(objects.getOrDefault(ref, Data.EMPTY).sequence))
                ? value : null;
    }

    FlowValue property(String name, String property) {
        FlowValue result = null;
        for (Ref ref : points.getOrDefault(name, Set.of())) {
            FlowValue value = objects.getOrDefault(ref, Data.EMPTY).properties.get(property);
            if (value == null) return null;
            result = result == null ? value : result.join(value);
        }
        return result;
    }

    void write(String name, String property, FlowValue value) {
        Set<Ref> refs = ensure(name);
        for (Ref ref : refs) {
            if (ref.parameter >= 0) changed.add(ref.parameter);
            Data previous = objects.getOrDefault(ref, Data.EMPTY);
            Map<String, FlowValue> fields = new HashMap<>(previous.properties);
            FlowValue old = fields.remove(property);
            if (fields.size() < MAX_PROPERTIES) {
                if (refs.size() == 1) fields.put(property, value);
                else if (old != null) fields.put(property, old.join(value));
            }
            objects.put(ref, new Data(Map.copyOf(fields), previous.sequence));
        }
    }

    void replaceSequence(String name, Sequence sequence) {
        Set<Ref> refs = points.getOrDefault(name, Set.of());
        for (Ref ref : refs) {
            if (ref.parameter >= 0) changed.add(ref.parameter);
            objects.put(ref, new Data(Map.of(), refs.size() == 1 ? sequence : null));
        }
    }

    void invalidate(String name) {
        for (Ref ref : points.getOrDefault(name, Set.of())) {
            if (ref.parameter >= 0) changed.add(ref.parameter);
            objects.remove(ref);
        }
    }

    void join(HeapState a, HeapState b) {
        parameters.putAll(a.parameters);
        changed.addAll(a.changed);
        changed.addAll(b.changed);
        if (a.points.equals(b.points) && a.objects.equals(b.objects)) {
            points.putAll(a.points);
            objects.putAll(a.objects);
            return;
        }
        Set<String> names = new HashSet<>(a.points.keySet());
        names.addAll(b.points.keySet());
        for (String name : names) {
            Set<Ref> left = a.points.get(name);
            Set<Ref> right = b.points.get(name);
            if (left != null && left.equals(right)) {
                points.put(name, left);
            } else {
                Set<Ref> union = new HashSet<>();
                if (left != null) union.addAll(left);
                if (right != null) union.addAll(right);
                if (left == null || right == null) union.add(new Ref(null, -1));
                if (union.size() > MAX_TARGETS) {
                    // Без множества целей нельзя считать состояние возможных псевдонимов неизменным.
                    points.clear();
                    objects.clear();
                    changed.addAll(parameters.keySet());
                    return;
                }
                points.put(name, Set.copyOf(union));
            }
        }
        Set<Ref> live = new HashSet<>(parameters.values());
        points.values().forEach(live::addAll);
        for (Ref ref : live) {
            Data left = a.objects.getOrDefault(ref, Data.EMPTY);
            Data right = b.objects.getOrDefault(ref, Data.EMPTY);
            if (left != Data.EMPTY || right != Data.EMPTY) objects.put(ref, left.merge(right));
        }
    }

    // В цикле один и тот же new создаёт новый объект на каждой итерации.
    // Не продолжаем накапливать идентификаторы, если ссылка уже менялась.
    void widen(HeapState before) {
        for (String name : Set.copyOf(points.keySet())) {
            if (!points.get(name).equals(before.points.get(name))) {
                invalidate(name);
                detach(name);
            }
        }
    }

    boolean sameAs(HeapState other) {
        return points.equals(other.points) && objects.equals(other.objects) && changed.equals(other.changed);
    }

    Map<Integer, Map<String, FlowValue>> effects() {
        Map<Integer, Map<String, FlowValue>> result = new HashMap<>();
        for (int index : changed) {
            Data data = objects.getOrDefault(parameters.get(index), Data.EMPTY);
            Map<String, FlowValue> writes = new HashMap<>();
            // Сохраняем номер формального аргумента, чтобы подставить значение из места вызова.
            data.properties.forEach((key, value) -> writes.put(key, value.withReason("", null)));
            if (data.sequence != null && data.sequence.collection()) {
                int count = data.sequence.values().size();
                writes.put(".size()", FlowValue.number(count, count));
            }
            result.put(index, Map.copyOf(writes));
        }
        return Map.copyOf(result);
    }
}
