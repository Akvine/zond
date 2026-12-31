package ru.akvine.zond.models;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;

import java.util.Set;

/** Границы метода с потерянной инструкцией. Идентификаторы нужны для проверки отсутствия обращений. */
public record IncompleteMethod(int firstLine, int lastLine, Set<String> names) {
    private static final DataKey<IncompleteMethod> KEY = new DataKey<>() {};
    private static final IncompleteMethod NONE = new IncompleteMethod(0, 0, Set.of());

    public IncompleteMethod {
        names = Set.copyOf(names);
    }

    public void mark(CompilationUnit unit) {
        unit.setData(KEY, this);
    }

    public static IncompleteMethod of(CompilationUnit unit) {
        return unit.containsData(KEY) ? unit.getData(KEY) : NONE;
    }

    public boolean present() {
        return firstLine > 0;
    }

    public boolean contains(int line) {
        return present() && line >= firstLine && line <= lastLine;
    }

    public boolean contains(Node node) {
        return present() && node.getBegin().filter(start -> contains(start.line)).isPresent();
    }

    public boolean mentions(String name) {
        return present() && names.contains(name);
    }
}
