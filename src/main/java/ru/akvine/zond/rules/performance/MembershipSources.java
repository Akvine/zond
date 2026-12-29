package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Для оценки contains важна структура, в которой ищут, даже если снаружи виден только Collection. */
public final class MembershipSources {
    private static final int MAX_LINKS = 12;
    private static final Set<String> WRAPPERS = Set.of("unmodifiableList", "unmodifiableCollection", "synchronizedList",
            "synchronizedCollection", "checkedList", "checkedCollection", "unmodifiableMap", "synchronizedMap");
    private static final Set<String> LINEAR = Set.of("ArrayDeque", "PriorityQueue", "ConcurrentLinkedQueue",
            "ConcurrentLinkedDeque", "CopyOnWriteArraySet", "LinkedBlockingQueue", "LinkedBlockingDeque",
            "ArrayBlockingQueue", "PriorityBlockingQueue");
    private final MembershipBounds bounds;
    private final MembershipIterations iterations;

    public MembershipSources(List<SourceFile> sources) {
        this.bounds = new MembershipBounds(sources);
        this.iterations = new MembershipIterations(bounds);
    }

    public record Origin(Node declaration, boolean mapValues) {
    }

    public record Repeated(Origin origin, Node loop) {
    }

    public Repeated repeated(MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getArguments().size() != 1
                || Loops.enclosingIteration(call).isEmpty() && call.findAncestor(LambdaExpr.class).isEmpty()) {
            return null;
        }
        Origin origin = expression(call.getScope().orElseThrow(), call.getNameAsString().equals("containsValue"), call, 0);
        return repeated(call, origin);
    }

    public Repeated repeated(MethodReferenceExpr reference) {
        boolean map = reference.getIdentifier().equals("containsValue");
        Expression receiver = Nodes.unwrap(reference.getScope());
        Origin origin;
        if (receiver.isTypeExpr()) {
            String name = MethodReferences.receiverName(reference);
            Node declared = name.isEmpty() ? null : LocalTypes.findDeclaration(reference, name).orElse(null);
            origin = declaration(declared, map, reference, 0);
        } else {
            origin = expression(receiver, map, reference, 0);
        }
        return repeated(reference, origin);
    }

    public Repeated repeated(Node usage, Origin origin) {
        if (origin == null || ConstantValues.isUnreachable(usage, null)) {
            return null;
        }
        Node loop = iterations.repeated(usage, origin.declaration());
        return loop == null ? null : new Repeated(origin, loop);
    }

    public Origin expression(Expression input, boolean map, Node search, int depth) {
        if (depth >= MAX_LINKS) {
            return null;
        }
        Expression current = Nodes.unwrap(input);
        if (current instanceof MethodCallExpr call) {
            return view(call, map, search, depth + 1);
        }
        if (current.isCastExpr()) {
            return expression(current.asCastExpr().getExpression(), map, search, depth + 1);
        }
        return declaration(LocalTypes.findDeclaration(current).orElse(null), map, search, depth);
    }

    public Origin declaration(Node target, boolean map, Node search, int depth) {
        if (target instanceof Parameter parameter) {
            return typed(parameter, parameter.getType(), map);
        }
        if (!(target instanceof VariableDeclarator variable) || depth >= MAX_LINKS) {
            return null;
        }
        boolean stable = variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                ? field.isFinal() : !ConstantValues.isReassigned(variable);
        Expression initial = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        if (initial == null || !stable) {
            return typed(target, variable.getType(), map);
        }
        if (initial.isNameExpr() || initial.isFieldAccessExpr() || initial.isCastExpr()) {
            Origin source = expression(initial, map, search, depth + 1);
            if (source != null || LocalTypes.findDeclaration(initial).isPresent()) {
                return source;
            }
        }
        if (initial instanceof MethodCallExpr call && isView(call)) {
            return view(call, map, search, depth + 1);
        }
        if (LinearSources.isSmall(variable) || bounds.smallCopy(variable, initial, search)) {
            return null;
        }
        if (initial instanceof ObjectCreationExpr copy && copy.getAnonymousClassBody().isEmpty()) {
            return typed(variable, copy.getType(), map);
        }
        return typed(target, variable.getType(), map);
    }

    public static Origin typed(Node target, Type type, boolean map) {
        boolean matches = map ? LinearSources.mapType(type) : LinearSources.listType(type);
        if (!matches && !map) {
            String name = LocalTypes.typeName(type);
            String owner = name.equals("ArrayDeque") || name.equals("PriorityQueue")
                    ? "java.util." : "java.util.concurrent.";
            matches = LINEAR.contains(name) && LibraryTypes.compatible(type, owner + name);
        }
        return matches ? new Origin(target, map) : null;
    }

    public static boolean arrayView(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return false;
        }
        return call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")
                || call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.List");
    }

    public static boolean isView(MethodCallExpr call) {
        String method = call.getNameAsString();
        return WRAPPERS.contains(method) || method.equals("values") || method.equals("subList")
                || method.equals("reversed") || arrayView(call);
    }

    public Origin view(MethodCallExpr call, boolean map, Node search, int depth) {
        String method = call.getNameAsString();
        if (WRAPPERS.contains(method) && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Collections")) {
            return expression(call.getArgument(0), map, search, depth);
        }
        if (!map && arrayView(call)) {
            Expression array = LocalTypes.aliasReference(call.getArgument(0));
            Node target = LocalTypes.findDeclaration(array).orElse(null);
            boolean many = target != null && (target instanceof Parameter parameter && parameter.isVarArgs()
                    || LocalTypes.declaredType(target).orElse("").endsWith("[]"));
            return !many || bounds.smallArray(array) ? null : new Origin(target, false);
        }
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression receiver = call.getScope().orElseThrow();
        if (!map && method.equals("values") && call.getArguments().isEmpty()) {
            return expression(receiver, true, search, depth);
        }
        if (method.equals("reversed") && call.getArguments().isEmpty()
                || !map && method.equals("subList") && call.getArguments().size() == 2 && !MembershipBounds.shortSlice(call)) {
            return expression(receiver, map, search, depth);
        }
        return null;
    }
}
