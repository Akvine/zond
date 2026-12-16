package ru.akvine.zond.models;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;

import java.lang.ref.SoftReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Разобранный исходный файл: путь + AST.
 * <p>
 * Узлы файла по типам запоминаются: одни и те же вызовы, присваивания и объявления просят сотни правил, и обходить
 * ради каждого все дерево заново - самая дорогая часть проверки. Дерево правила не меняют, поэтому список,
 * собранный один раз, остается верным до конца проверки. По той же причине запоминается и текст файла
 */
public final class SourceFile {
    private final Path path;
    private final CompilationUnit unit;

    // Тип, о котором спросили, -> его узлы в порядке обхода дерева. Заполняется из нескольких потоков
    private final Map<Class<?>, List<? extends Node>> nodesByType = new ConcurrentHashMap<>();
    // Все узлы файла в том порядке, в каком их обходит unit.findAll(...)
    private volatile NodeIndex index;
    // Текст занимает память, сравнимую с самим файлом: когда ее не хватает, он освобождается и печатается заново
    private volatile SoftReference<String> text = new SoftReference<>(null);

    public SourceFile(Path path, CompilationUnit unit) {
        this.path = path;
        this.unit = unit;
    }

    public Path path() {
        return path;
    }

    public CompilationUnit unit() {
        return unit;
    }

    /**
     * То же, что {@code unit().findAll(type)}, но дерево обходится один раз на файл, а не при каждом вызове
     *
     * @return узлы файла заданного типа и его наследников в порядке обхода дерева; список новый, его можно менять
     */
    public <N extends Node> List<N> findAll(Class<N> type) {
        return new ArrayList<>(nodesOf(type));
    }

    /**
     * @return узлы файла заданного типа, которые проходят условие
     */
    public <N extends Node> List<N> findAll(Class<N> type, Predicate<N> condition) {
        List<N> found = new ArrayList<>();
        for (N node : nodesOf(type)) {
            if (condition.test(node)) {
                found.add(node);
            }
        }
        return found;
    }

    /**
     * То же, что {@code unit().toString()}, но файл печатается один раз, а не для каждого правила
     *
     * @return текст файла, напечатанный по дереву: с единым оформлением, каким бы ни был исходник
     */
    public String text() {
        String printed = text.get();
        if (printed == null) {
            synchronized (this) {
                printed = text.get();
                if (printed == null) {
                    printed = unit.toString();
                    text = new SoftReference<>(printed);
                }
            }
        }
        return printed;
    }

    /** Общий список только для чтения. Для сортировки или удаления узлов используйте {@link #findAll(Class)}. */
    @SuppressWarnings("unchecked")
    public <N extends Node> List<N> nodesOf(Class<N> type) {
        return (List<N>) nodesByType.computeIfAbsent(type, this::collect);
    }

    private List<Node> collect(Class<?> type) {
        NodeIndex current = index;
        if (current == null) {
            current = buildIndex();
        }
        return current.lookup(type);
    }

    private synchronized NodeIndex buildIndex() {
        if (index == null) {
            List<Node> ordered = new ArrayList<>();
            Map<Class<?>, List<Node>> groups = new HashMap<>();
            unit.walk(Node.TreeTraversal.PREORDER, node -> {
                ordered.add(node);
                groups.computeIfAbsent(node.getClass(), key -> new ArrayList<>()).add(node);
            });
            groups.replaceAll((key, group) -> List.copyOf(group));
            index = new NodeIndex(List.copyOf(ordered), Map.copyOf(groups));
        }
        return index;
    }

    /** Для конкретного класса достаточно его группы. Для общего предка сохраняем порядок обхода дерева. */
    public record NodeIndex(List<Node> ordered, Map<Class<?>, List<Node>> groups) {
        public List<Node> lookup(Class<?> type) {
            if (type == Node.class) {
                return ordered;
            }
            for (Class<?> actual : groups.keySet()) {
                if (actual != type && type.isAssignableFrom(actual)) {
                    return ordered.stream().filter(type::isInstance).toList();
                }
            }
            return groups.getOrDefault(type, List.of());
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SourceFile file && Objects.equals(path, file.path) && Objects.equals(unit, file.unit);
    }

    @Override
    public int hashCode() {
        // Сравнение по-прежнему учитывает AST. Хеш пути избавляет от полного обхода дерева при запросах к Map.
        return Objects.hashCode(path);
    }

    @Override
    public String toString() {
        return "SourceFile[path=" + path + "]";
    }
}
