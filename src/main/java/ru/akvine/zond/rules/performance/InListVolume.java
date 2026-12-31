package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.flow.ArrayContents;
import ru.akvine.zond.rules.support.DaoSelections;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryRead;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Идём от конкретного значения IN только по операциям, переносящим размер входной коллекции. */
public final class InListVolume {
    private static final int MAX_DEPTH = 28;
    private static final int MAX_STEPS = 192;
    private static final Set<String> TRANSFORMS = Set.of("stream", "parallelStream", "map", "filter", "peek",
            "mapToObj", "mapToInt", "mapToLong", "mapToDouble", "boxed", "parallel", "sequential",
            "takeWhile", "dropWhile", "unordered", "distinct", "sorted", "collect", "toList", "toArray",
            "limit", "skip", "subList", "getContent", "keySet", "values", "entrySet", "reversed");
    private static final Set<String> COPIES = Set.of("ArrayList", "LinkedList", "HashSet", "TreeSet",
            "LinkedHashSet", "ArrayDeque", "CopyOnWriteArrayList", "Vector");
    private final InListRequest requests;
    private final Set<Node> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
    private int remaining = MAX_STEPS;

    public InListVolume(ProjectClasses classes) {
        this.requests = new InListRequest(classes);
    }

    public record Origin(Node site, String reason, InvocationFrame frame) {
    }

    public Origin bound(InvocationFrame.Value value, MethodCallExpr execution) {
        Expression argument = value.input();
        if (!Evidence.before(argument, execution)) {
            return inspect(value);
        }
        Node scope = Nodes.enclosingCallable(execution).orElse(null);
        InListBindingTime timing = InListBindingTime.of(argument);
        if (scope == null || timing == null) {
            return inspect(value);
        }
        if (timing.limited(scope, execution)) {
            return null;
        }
        if (timing.live()) {
            InListWrites changes = InListWrites.between(scope, timing.source(), argument, execution);
            for (Expression source : changes.sources()) {
                Origin growth = inspect(value.nested(source));
                if (growth != null) {
                    return growth;
                }
            }
            if (changes.cleared()) {
                return null;
            }
        }
        return inspect(value);
    }

    public Origin inspect(InvocationFrame.Value value) {
        return inspect(value, List.of());
    }

    public Origin inspect(InvocationFrame.Value value, List<String> path) {
        Expression input = value.input();
        if (--remaining < 0 || visiting.size() >= MAX_DEPTH || input.isLiteralExpr()
                || !value.frame().numbers().reachable(input) || !visiting.add(input)) {
            return null;
        }
        try {
            return path.isEmpty() ? follow(value) : requests.follow(this, value, path);
        } finally {
            visiting.remove(input);
        }
    }

    public Origin follow(InvocationFrame.Value value) {
        Expression input = value.input();
        if (input instanceof MethodCallExpr call) {
            return call(value, call);
        }
        if (input instanceof ObjectCreationExpr object) {
            return constructorCopy(object)
                    ? inspect(value.nested(object.getArgument(0))) : null;
        }
        if (input.isNameExpr() || input.isFieldAccessExpr()) {
            if (InListLimits.guarded(value)) {
                return null;
            }
            InListWrites writes = InListWrites.before(input);
            for (Expression source : writes.sources()) {
                Origin growth = inspect(value.nested(source));
                if (growth != null) {
                    return growth;
                }
            }
            if (writes.cleared()) {
                return null;
            }
            if (input.isFieldAccessExpr() || LocalTypes.findDeclaration(input).orElse(null) instanceof Parameter) {
                return requests.follow(this, value, List.of());
            }
        }
        return sources(value, List.of());
    }

    public Origin sources(InvocationFrame.Value value, List<String> path) {
        for (InvocationFrame.Value source : value.sources()) {
            Origin found = inspect(source, path);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    public Origin call(InvocationFrame.Value value, MethodCallExpr call) {
        if (InListLimits.capped(value)) {
            return null;
        }
        String method = call.getNameAsString();
        Expression receiver = call.getScope().orElse(null);
        int count = call.getArguments().size();
        if (count == 1 && copy(call)) {
            return inspect(value.nested(call.getArgument(0)));
        }
        if (method.equals("concat") && count == 2 && LibrarySymbols.on(call, "java.util.stream.Stream")) {
            Origin first = inspect(value.nested(call.getArgument(0)));
            return first != null ? first : inspect(value.nested(call.getArgument(1)));
        }
        if (receiver != null && method.equals("flatMap") && count == 1) {
            Origin expanded = expansion(value, Nodes.unwrap(call.getArgument(0)), receiver);
            return expanded != null ? expanded : inspect(value.nested(receiver));
        }
        if (receiver != null && TRANSFORMS.contains(method) && !method.equals("stream")) {
            return inspect(value.nested(receiver));
        }
        QueryRead read = QueryRead.collectionInput(call);
        if (read == null && Evidence.named(call, "getResultList", "getResultStream", "stream", "list",
                "query", "queryForList", "listOfRows", "set")
                && Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration owner) {
            read = new DaoSelections(owner).collectionInput(call);
        }
        if (read != null && read.source() != QueryRead.Source.FILE) {
            return new Origin(call, "собран из результата " + method + "() без ограничения строк", value.frame());
        }
        if (receiver != null && method.equals("stream")) {
            return inspect(value.nested(receiver));
        }
        if (receiver != null && count == 0) {
            return InListLimits.guarded(value) ? null : requests.follow(this, value, List.of());
        }
        return sources(value, List.of());
    }

    public Origin expansion(InvocationFrame.Value value, Expression function, Expression receiver) {
        if (function instanceof LambdaExpr lambda && lambda.getExpressionBody().isPresent()) {
            return inspect(value.nested(lambda.getExpressionBody().get()));
        }
        if (function instanceof MethodReferenceExpr ref && ref.getIdentifier().equals("stream")
                && receiver instanceof MethodCallExpr stream && stream.getNameAsString().equals("stream")
                && stream.getScope().orElse(null) instanceof MethodCallExpr factory
                && factory.getArguments().size() == 1 && factory.getNameAsString().equals("of")
                && (LibrarySymbols.on(factory, "java.util.List") || LibrarySymbols.on(factory, "java.util.Set"))) {
            return inspect(value.nested(factory.getArgument(0)));
        }
        return null;
    }

    public static boolean constructorCopy(ObjectCreationExpr creation) {
        return COPIES.contains(creation.getType().getNameAsString()) && creation.getArguments().size() == 1;
    }

    public static boolean copy(MethodCallExpr call) {
        if (Evidence.named(call, "copyOf", "asList", "of")) {
            if (call.getNameAsString().equals("copyOf")) {
                return LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set");
            }
            Expression input = call.getArgument(0);
            return (LibrarySymbols.on(call, "java.util.Arrays") || LibrarySymbols.on(call, "java.util.List")
                    || LibrarySymbols.on(call, "java.util.Set") || LibrarySymbols.on(call, "java.util.stream.Stream"))
                    && ArrayContents.spreads(call, LocalTypes.typeOf(input).orElse(""));
        }
        return Evidence.named(call, "unmodifiableList", "unmodifiableSet", "unmodifiableCollection",
                "synchronizedList", "synchronizedSet") && LibrarySymbols.on(call, "java.util.Collections");
    }
}
