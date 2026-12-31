package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** У срезов общий источник, но собственные версии. Два одинаковых вызова subList создают разные окна. */
public record ListStorage(IterationOrigin root, Expression value, Layout layout, MethodCallExpr slice,
                          ListStorage parent, boolean readOnly) {
    public enum Layout {
        ARRAY, LINKED, VECTOR, COPY_ON_WRITE, FIXED, UNKNOWN
    }

    public static ListStorage of(Expression expression, LocalDefinitions definitions) {
        return resolve(Nodes.unwrap(expression), definitions, 0);
    }

    public static ListStorage resolve(Expression expression, LocalDefinitions definitions, int depth) {
        Expression value = definitions.source(expression);
        if (value == expression && LocalTypes.findDeclaration(expression).orElse(null) instanceof VariableDeclarator field
                && ConstantDeclarations.stable(field) && field.getInitializer().isPresent()) {
            value = Nodes.unwrap(field.getInitializer().get());
        }
        if (depth < 12 && value instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if (call.getScope().isPresent() && slice(call)) {
                ListStorage source = resolve(call.getScope().get(), definitions, depth + 1);
                return new ListStorage(source.root, source.value, source.layout, call, source, source.readOnly);
            }
            if (wrapper(call)) {
                ListStorage source = resolve(call.getArgument(0), definitions, depth + 1);
                return name.equals("unmodifiableList") ? new ListStorage(source.root, source.value,
                        source.layout, source.slice, source.parent, true) : source;
            }
            if (name.equals("reversed") && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                return resolve(call.getScope().get(), definitions, depth + 1);
            }
            if (name.equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
                return new ListStorage(IterationOrigin.of(value), value, Layout.FIXED, null, null, false);
            }
            if (Evidence.named(call, "of", "copyOf") && LibrarySymbols.on(call, "java.util.List")
                    || Evidence.named(call, "emptyList", "singletonList", "nCopies")
                    && LibrarySymbols.on(call, "java.util.Collections")
                    || name.equals("toList") && call.getScope().filter(IterationBounds::isStream).isPresent()) {
                return new ListStorage(IterationOrigin.of(value), value, Layout.FIXED, null, null, true);
            }
        }
        return new ListStorage(IterationOrigin.of(value), value, layout(value, expression), null, null, false);
    }

    public static boolean slice(MethodCallExpr call) {
        return call.getNameAsString().equals("subList") && call.getArguments().size() == 2 && call.getScope().isPresent();
    }

    public static boolean wrapper(MethodCallExpr call) {
        return !call.getArguments().isEmpty() && Evidence.named(call, "synchronizedList", "unmodifiableList", "checkedList")
                && LibrarySymbols.on(call, "java.util.Collections");
    }

    public static Layout layout(Expression value, Expression original) {
        String name;
        if (value instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()
                && LinearSources.listType(creation.getType())) {
            name = creation.getType().getNameAsString();
        } else if (LinearSources.isList(original)) {
            name = LocalTypes.typeOf(original).orElse("");
        } else {
            return Layout.UNKNOWN;
        }
        return switch (name) {
            case "ArrayList" -> Layout.ARRAY;
            case "Vector", "Stack" -> Layout.VECTOR;
            case "LinkedList" -> Layout.LINKED;
            case "CopyOnWriteArrayList" -> Layout.COPY_ON_WRITE;
            default -> Layout.UNKNOWN;
        };
    }

    public boolean invalidates(ListStorage observed) {
        if (observed.slice == null || !root.equals(observed.root) || slice == observed.slice) {
            return false;
        }
        if (layout != Layout.COPY_ON_WRITE) {
            for (ListStorage ancestor = parent; ancestor != null; ancestor = ancestor.parent) {
                if (ancestor.slice == observed.slice) {
                    return false;
                }
            }
        }
        return true;
    }

    public ListStorage bind(ListStorage actual) {
        if (slice == null) {
            return !readOnly || actual.readOnly ? actual : new ListStorage(actual.root, actual.value,
                    actual.layout, actual.slice, actual.parent, true);
        }
        ListStorage outer = parent.bind(actual);
        return new ListStorage(outer.root, outer.value, outer.layout, slice, outer, readOnly || outer.readOnly);
    }

    public static Expression iterationSource(Expression receiver) {
        Expression current = receiver;
        for (int step = 0; step < 12; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)) {
                break;
            }
            if (slice(call) || call.getNameAsString().equals("reversed") && call.getScope().isPresent()) {
                current = call.getScope().orElseThrow();
            } else if (wrapper(call)) {
                current = call.getArgument(0);
            } else {
                break;
            }
        }
        return current;
    }
}
