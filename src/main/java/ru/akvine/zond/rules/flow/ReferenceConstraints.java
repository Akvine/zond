package ru.akvine.zond.rules.flow;

import ru.akvine.zond.rules.flow.HeapState.Ref;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Факты a != b относятся к самим объектам, а не к изменяемым именам переменных. */
public record ReferenceConstraints(Set<Pair> pairs) {
    public static final ReferenceConstraints EMPTY = new ReferenceConstraints(Set.of());
    private static final int CAPACITY = 64;
    private static final int MAX_EXPORTED = 8;

    public record Distinct(String left, String right) {
    }

    public record Pair(Ref first, Ref second) {
        @Override
        public int hashCode() {
            return System.identityHashCode(first) ^ System.identityHashCode(second);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Pair pair && (first == pair.first && second == pair.second
                    || first == pair.second && second == pair.first);
        }
    }

    public boolean distinct(Ref left, Ref right) {
        return left != right && (left.fresh && (right.fresh || right.parameter >= 0)
                || right.fresh && left.parameter >= 0
                || !pairs.isEmpty() && pairs.contains(new Pair(left, right)));
    }

    public ReferenceConstraints separate(Ref left, Ref right) {
        if (left == right || pairs.size() >= CAPACITY || distinct(left, right)) {
            return this;
        }
        Set<Pair> next = new HashSet<>(pairs);
        next.add(new Pair(left, right));
        return new ReferenceConstraints(Set.copyOf(next));
    }

    public ReferenceConstraints replace(Ref from, Ref to) {
        if (pairs.isEmpty()) {
            return this;
        }
        Set<Pair> next = new HashSet<>();
        for (Pair pair : pairs) {
            next.add(new Pair(pair.first == from ? to : pair.first, pair.second == from ? to : pair.second));
        }
        return new ReferenceConstraints(Set.copyOf(next));
    }

    public ReferenceConstraints intersect(ReferenceConstraints other) {
        if (pairs.isEmpty() || other.pairs.isEmpty()) {
            return EMPTY;
        }
        if (this == other) {
            return this;
        }
        Set<Pair> common = new HashSet<>(pairs);
        common.retainAll(other.pairs);
        return new ReferenceConstraints(Set.copyOf(common));
    }

    public Set<Distinct> export(Map<Ref, String> paths) {
        if (paths.size() < 2 || paths.size() > MAX_EXPORTED) {
            return Set.of();
        }
        List<Map.Entry<Ref, String>> entries = new ArrayList<>(paths.entrySet());
        entries.sort(Map.Entry.comparingByValue());
        Set<Distinct> result = new HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            Map.Entry<Ref, String> left = entries.get(i);
            for (int j = i + 1; j < entries.size(); j++) {
                Map.Entry<Ref, String> right = entries.get(j);
                if (distinct(left.getKey(), right.getKey())) {
                    result.add(new Distinct(left.getValue(), right.getValue()));
                }
            }
        }
        return Set.copyOf(result);
    }
}
