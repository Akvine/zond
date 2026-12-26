package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;

import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Места записи в порядке обхода веток. Одинаковый текст в двух ветках представляет две
 * разные записи, а повторный проход цикла может встретить тот же узел ещё раз.
 * Для одного определения, самого частого случая, таблицу не создаём.
 */
public final class DefinitionSites extends AbstractSet<Node> {
    private Node single;
    private LinkedHashMap<Site, Node> multiple;

    public DefinitionSites() {
    }

    public DefinitionSites(Node first) {
        single = Objects.requireNonNull(first);
    }

    public DefinitionSites copy() {
        DefinitionSites copy = new DefinitionSites();
        copy.single = single;
        if (multiple != null) {
            copy.multiple = new LinkedHashMap<>(multiple);
        }
        return copy;
    }

    @Override
    public boolean add(Node node) {
        Objects.requireNonNull(node);
        if (multiple == null) {
            if (single == node) {
                return false;
            }
            if (single == null) {
                single = node;
                return true;
            }
            multiple = new LinkedHashMap<>(4);
            multiple.put(new Site(single), single);
            single = null;
        }
        return multiple.putIfAbsent(new Site(node), node) == null;
    }

    @Override
    public boolean contains(Object candidate) {
        if (!(candidate instanceof Node node)) {
            return false;
        }
        return multiple == null ? single == node : multiple.containsKey(new Site(node));
    }

    @Override
    public int size() {
        if (multiple != null) {
            return multiple.size();
        }
        return single == null ? 0 : 1;
    }

    @Override
    public Iterator<Node> iterator() {
        if (multiple != null) {
            return multiple.values().iterator();
        }
        return single == null ? Collections.emptyIterator() : Collections.singleton(single).iterator();
    }

    @Override
    public boolean removeIf(Predicate<? super Node> filter) {
        Objects.requireNonNull(filter);
        if (multiple != null) {
            return multiple.values().removeIf(filter);
        }
        if (single == null || !filter.test(single)) {
            return false;
        }
        single = null;
        return true;
    }

    @Override
    public boolean remove(Object candidate) {
        if (!(candidate instanceof Node node)) {
            return false;
        }
        if (multiple != null) {
            return multiple.remove(new Site(node)) != null;
        }
        if (single != node) {
            return false;
        }
        single = null;
        return true;
    }

    @Override
    public void clear() {
        single = null;
        multiple = null;
    }

    public record Site(Node node) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Site site && node == site.node;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(node);
        }
    }
}
