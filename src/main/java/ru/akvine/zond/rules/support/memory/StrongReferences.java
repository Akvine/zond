package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;

/** Ищет сильный путь от сохраняемого значения к конкретному объекту. */
public final class StrongReferences {
    private static final int MAX_DEPTH = 10;
    private static final int MAX_NODES = 320;
    private static final Set<String> FACTORIES = Set.of("List", "Set", "Map", "Optional");
    private static final Set<String> WRAPPERS = Set.of("singleton", "singletonList", "singletonMap", "nCopies",
            "unmodifiableMap", "unmodifiableSet", "unmodifiableList", "unmodifiableCollection");

    private final ProjectClasses classes;
    private final Node target;
    private final MethodCallExpr storage;
    private final StoredIdentity identity;
    private final Parameter computedKey;
    private int remaining = MAX_NODES;

    public StrongReferences(ProjectClasses classes, Node target, Parameter computedKey, MethodCallExpr storage) {
        this.storage = storage;
        this.identity = new StoredIdentity(target, storage);
        this.classes = classes;
        this.target = target;
        this.computedKey = computedKey;
    }

    public boolean retains(Expression value) {
        return target != null && retains(value, MAX_DEPTH);
    }

    private boolean retains(Expression value, int depth) {
        if (depth <= 0 || --remaining < 0) {
            return false;
        }
        Expression current = ReferenceOrigins.unwrap(value);
        Node definition = ReferenceOrigins.declaration(current);
        if (definition == target && identity.same(current) || computedKey != null && definition == computedKey) {
            return true;
        }
        if (definition instanceof VariableDeclarator variable) {
            Expression initial = ReferenceOrigins.initializer(variable);
            return initial != null && initial != current
                    && (retains(initial, depth - 1)
                    || StoredElements.retains(variable, storage, item -> retains(item, depth - 1)));
        }
        if (current instanceof LambdaExpr lambda) {
            return captured(lambda.getBody(), depth - 1);
        }
        if (current instanceof MethodReferenceExpr reference) {
            // this.field::close запоминает результат чтения поля, а () -> this.field.close() — сам this.
            return retains(reference.getScope(), depth - 1);
        }
        if (current instanceof ArrayCreationExpr array) {
            return array.getInitializer().filter(items -> retains(items, depth - 1)).isPresent();
        }
        if (current instanceof ArrayInitializerExpr items) {
            return any(items.getValues(), depth - 1);
        }
        if (current instanceof ConditionalExpr choice) {
            Expression selected = identity.selected(choice);
            if (selected != null) {
                return retains(selected, depth - 1);
            }
            return retains(choice.getThenExpr(), depth - 1) && retains(choice.getElseExpr(), depth - 1);
        }
        if (current instanceof MethodCallExpr factory) {
            return factoryResult(factory, depth - 1);
        }
        if (current instanceof ObjectCreationExpr creation) {
            if (capturesOuter(creation, depth - 1)) {
                return true;
            }
            for (int index = 0; index < creation.getArguments().size() && remaining > 0; index++) {
                if (retains(creation.getArgument(index), depth - 1)
                        && StoredArguments.stores(classes, creation, index)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean any(Iterable<Expression> values, int depth) {
        for (Expression value : values) {
            if (remaining <= 0) {
                break;
            }
            if (retains(value, depth)) {
                return true;
            }
        }
        return false;
    }

    private boolean factoryResult(MethodCallExpr factory, int depth) {
        String name = factory.getNameAsString();
        if (name.equals("requireNonNull") && !factory.getArguments().isEmpty()
                && LibrarySymbols.qualified(factory, "java.util.Objects")) {
            return retains(factory.getArgument(0), depth);
        }
        if (name.equals("toList") && factory.getScope().orElse(null) instanceof MethodCallExpr stream
                && stream.getNameAsString().equals("of")
                && LibrarySymbols.qualified(stream, "java.util.stream.Stream")) {
            return !StoredIdentity.copiesArray(stream) && any(stream.getArguments(), depth);
        }
        return storesArguments(factory) && any(factory.getArguments(), depth);
    }

    private boolean storesArguments(MethodCallExpr factory) {
        String method = factory.getNameAsString();
        if (method.equals("of")) {
            for (String type : FACTORIES) {
                if (LibrarySymbols.qualified(factory, "java.util." + type)) {
                    return type.equals("Optional") || !StoredIdentity.copiesArray(factory);
                }
            }
        }
        return switch (method) {
            case "ofNullable" -> LibrarySymbols.qualified(factory, "java.util.Optional");
            case "asList" -> LibrarySymbols.qualified(factory, "java.util.Arrays");
            case "entry", "ofEntries" -> LibrarySymbols.qualified(factory, "java.util.Map");
            default -> WRAPPERS.contains(method) && LibrarySymbols.qualified(factory, "java.util.Collections");
        };
    }

    private boolean capturesOuter(ObjectCreationExpr creation, int depth) {
        if (!(target instanceof TypeDeclaration<?> owner) || creation.getScope().isPresent()) {
            return false;
        }
        if (creation.getAnonymousClassBody().isPresent()) {
            return creation.getAnonymousClassBody().get().stream().anyMatch(member -> captured(member, depth));
        }
        TypeDeclaration<?> created = classes.resolveType(creation.getType()).orElse(null);
        return created != null && !created.isStatic() && created.getParentNode().orElse(null) == owner
                && created.getMembers().stream().anyMatch(member -> captured(member, depth));
    }

    private boolean captured(Node body, int depth) {
        Deque<Node> pending = new ArrayDeque<>();
        pending.push(body);
        while (!pending.isEmpty() && --remaining >= 0) {
            Node part = pending.pop();
            if (part instanceof ThisExpr self && ReferenceOrigins.declaration(self) == target) {
                return true;
            }
            if (part instanceof NameExpr name && capturedName(name, body, depth)) {
                return true;
            }
            if (part instanceof MethodCallExpr call && call.getScope().isEmpty()
                    && target instanceof TypeDeclaration<?> owner
                    && MethodCalls.findCallee(call, owner).filter(method -> !method.isStatic()).isPresent()) {
                return true;
            }
            if (!(part instanceof TypeDeclaration<?>) && pending.size() + part.getChildNodes().size() <= MAX_NODES) {
                pending.addAll(part.getChildNodes());
            }
        }
        return false;
    }

    private boolean capturedName(NameExpr usage, Node body, int depth) {
        Node root = LocalTypes.findDeclaration(usage).orElse(null);
        if (root == null || Nodes.isInside(root, body)) {
            return false;
        }
        if (root instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (field.isStatic() || field.getParentNode().orElse(null) != target) {
                return false;
            }
            return !field.isFinal() || !(variable.getType().isPrimitiveType()
                    || LocalTypes.typeName(variable.getType()).equals("String"))
                    || variable.getInitializer().filter(Expression::isLiteralExpr).isEmpty();
        }
        return retains(usage, depth);
    }
}
