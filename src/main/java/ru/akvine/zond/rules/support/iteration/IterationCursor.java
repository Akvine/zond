package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Идентичность итератора не совпадает с идентичностью коллекции.
 * Два вызова xs.iterator() возвращают независимые позиции даже при одном источнике. */
public record IterationCursor(Node key, MethodCallExpr creation, IterationView view, Integer start, boolean list,
                              boolean enumeration) {
    private static final Set<String> TYPES = Set.of("Iterator", "ListIterator", "Enumeration");
    private static final Set<String> START = Set.of("iterator", "listIterator", "descendingIterator");
    private static final Set<String> EMPTY = Set.of("emptyEnumeration", "emptyIterator", "emptyListIterator");

    public static IterationCursor find(Expression receiver) {
        Expression value = Nodes.unwrap(receiver);
        Expression initial = LocalTypes.initialExpression(value);
        Node key = LocalTypes.aliasRoot(value).orElse(value);
        if (initial instanceof MethodCallExpr call) {
            IterationCursor cursor = create(call, key);
            if (cursor != null) {
                return cursor;
            }
        }
        String type = LocalTypes.typeOf(value).orElse("");
        if (!TYPES.contains(type) || custom(value, type)) {
            return null;
        }
        return new IterationCursor(key, null, null, null, type.equals("ListIterator"), type.equals("Enumeration"));
    }

    private static boolean custom(Expression value, String type) {
        if (ProjectDeclarations.of(value).find(type, value).isPresent()) {
            return true;
        }
        return value.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isAsterisk() && item.getNameAsString().endsWith("." + type)
                        && !item.getNameAsString().equals("java.util." + type));
    }

    private static IterationCursor create(MethodCallExpr call, Node key) {
        String name = call.getNameAsString();
        if (START.contains(name) && call.getScope().isPresent()) {
            boolean list = name.equals("listIterator");
            Integer position = 0;
            if (list && call.getArguments().size() == 1) {
                position = IterationView.number(call.getArgument(0));
            } else if (!call.getArguments().isEmpty()) {
                return null;
            }
            return new IterationCursor(key, call, IterationView.of(call.getScope().get()), position, list, false);
        }
        if (name.equals("enumeration") && call.getArguments().size() == 1
                && LibrarySymbols.qualified(call, "java.util.Collections")) {
            return new IterationCursor(key, call, IterationView.of(call.getArgument(0)), 0, false, true);
        }
        if (EMPTY.contains(name) && LibrarySymbols.qualified(call, "java.util.Collections")) {
            IterationView source = new IterationView(call, IterationView.Kind.NORMAL, 0);
            return new IterationCursor(key, call, source, 0, name.equals("emptyListIterator"),
                    name.equals("emptyEnumeration"));
        }
        return null;
    }

    public boolean same(Expression other) {
        return key == LocalTypes.aliasRoot(Nodes.unwrap(other)).orElse(other);
    }

    public boolean accepts(String method) {
        if (enumeration) {
            return method.equals("nextElement");
        }
        return switch (method) {
            case "next", "remove", "forEachRemaining" -> true;
            case "set", "add", "previous" -> list;
            default -> false;
        };
    }

    public boolean startsAtEnd() {
        if (!list || view == null || creation == null || creation.getArguments().size() != 1) {
            return false;
        }
        Expression index = Nodes.unwrap(creation.getArgument(0));
        return index instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getArguments().isEmpty() && call.getScope().isPresent()
                && view.same(IterationView.of(call.getScope().get()));
    }

    public boolean invalidStart(Integer size) {
        return list && start != null && (start < 0 || size != null && start > size);
    }
}
