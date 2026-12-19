package ru.akvine.zond.rules.flow;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import ru.akvine.zond.rules.flow.FlowState.Implication;

/**
 * Следствия для одного состояния потока. Порядок обхода при объединении веток влияет на то,
 * какие связи попадут в лимит. При копировании состояния разделяем данные до первой записи.
 */
public final class ImplicationIndex {
    public record Link(String variable, boolean whenNull, String target) {
        public Link(Implication implication) {
            this(implication.variable(), implication.whenNull(), implication.target());
        }
    }

    private LinkedHashMap<Link, Implication> links;
    private Map<String, List<Implication>> byVariable;
    private boolean shared;

    public void adopt(ImplicationIndex source) {
        links = source.links;
        byVariable = source.byVariable;
        shared = links != null;
        source.shared = shared;
    }

    public int size() {
        return links == null ? 0 : links.size();
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    public Collection<Implication> all() {
        return links == null ? List.of() : Collections.unmodifiableCollection(links.values());
    }

    public Implication matching(Implication implication) {
        return links == null ? null : links.get(new Link(implication));
    }

    public void put(Implication implication) {
        prepareWrite();
        links.putLast(new Link(implication), implication);
    }

    public void removeIf(Predicate<Implication> predicate) {
        if (isEmpty()) {
            return;
        }
        // Присваивание посторонней переменной не должно копировать весь индекс ветки.
        if (shared) {
            if (links.values().stream().noneMatch(predicate)) {
                return;
            }
            prepareWrite();
        }
        if (links.values().removeIf(predicate)) {
            byVariable = null;
        }
    }

    public List<Implication> forVariable(String variable) {
        if (isEmpty()) {
            return List.of();
        }
        if (byVariable == null) {
            Map<String, List<Implication>> grouped = new HashMap<>();
            for (Implication implication : links.values()) {
                grouped.computeIfAbsent(implication.variable(), ignored -> new ArrayList<>(2)).add(implication);
            }
            grouped.replaceAll((name, group) -> List.copyOf(group));
            byVariable = grouped;
        }
        return byVariable.getOrDefault(variable, List.of());
    }

    private void prepareWrite() {
        if (links == null) {
            links = new LinkedHashMap<>(4);
        } else if (shared) {
            links = new LinkedHashMap<>(links);
        }
        shared = false;
        byVariable = null;
    }
}
