package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.Statement;
import java.util.Optional;
import java.util.Set;

/** Общие условия для правил, оценивающих стоимость повторного обхода одного источника. */
public final class LinearSources {
    private static final Set<String> LISTS = Set.of(
            "List", "ArrayList", "LinkedList", "CopyOnWriteArrayList", "Vector", "Stack");
    private static final Set<String> OTHER_COLLECTIONS = Set.of(
            "Collection", "Set", "HashSet", "LinkedHashSet", "TreeSet", "SortedSet", "NavigableSet",
            "Deque", "Queue", "ArrayDeque", "PriorityQueue", "CopyOnWriteArraySet", "ConcurrentLinkedQueue");
    private static final Set<String> VIEWS = Set.of("entrySet", "keySet", "values");
    private static final Set<String> MAPS = Set.of(
            "Map", "HashMap", "LinkedHashMap", "TreeMap", "ConcurrentMap", "ConcurrentHashMap",
            "SortedMap", "NavigableMap", "WeakHashMap", "IdentityHashMap", "EnumMap");

    private LinearSources() {}

    public static boolean isList(Expression receiver) {
        return LibraryTypes.matches(receiver, LISTS);
    }

    public static boolean isCollection(Expression source) {
        if (mapView(source)) {
            return true;
        }
        return isList(source) || LibraryTypes.matches(source, OTHER_COLLECTIONS);
    }

    public static boolean isMap(Expression receiver) {
        return LibraryTypes.matches(receiver, MAPS);
    }

    public static boolean mapView(Expression source) {
        return source instanceof MethodCallExpr call && VIEWS.contains(call.getNameAsString())
                && call.getArguments().isEmpty()
                && call.getScope().filter(LinearSources::isMap).isPresent();
    }

    public static boolean isSmall(Node declaration) {
        if (!(declaration instanceof VariableDeclarator variable)) {
            return false;
        }
        if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isFinal()) {
            return false;
        }
        return variable.getInitializer().filter(IterationBounds::isSmallSource).isPresent()
                && !ConstantValues.isReassigned(variable);
    }

    private static boolean reassignedIn(Node loop, Node declaration) {
        if (declaration.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (field.isFinal()) {
                return false;
            }
        } else if (!ConstantValues.isReassigned(declaration)) {
            return false;
        }
        return loop.findFirst(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == declaration).isPresent();
    }

    /** Если внутренний цикл ограничен, операция всё ещё может повторяться по всему внешнему набору. */
    public static Optional<Node> repeatedSource(Node usage, Expression source) {
        if (!source.isNameExpr() && !source.isFieldAccessExpr() && !mapView(source)) {
            return Optional.empty();
        }
        Optional<Node> iteration = Loops.enclosingIteration(usage);
        if (iteration.isEmpty() || LazyPipeline.insideDormantCallback(usage)
                || (!(usage instanceof Statement) && Loops.endsIteration(usage))) {
            return Optional.empty();
        }
        Expression base = source instanceof MethodCallExpr call ? Nodes.unwrap(call.getScope().orElseThrow()) : source;
        Node declaration = LocalTypes.findDeclaration(base).orElse(null);
        if (declaration == null || isSmall(declaration)) {
            return Optional.empty();
        }
        while (iteration.isPresent()) {
            Node loop = iteration.get();
            if (!Loops.isDeclaredOutside(loop, declaration) || reassignedIn(loop, declaration)) {
                break;
            }
            if (!IterationBounds.isSmallIteration(loop) && !CodeContexts.isRetryLoop(loop)
                    && !CodeContexts.isChainWalk(loop)) {
                return iteration;
            }
            iteration = Loops.enclosingIteration(loop);
        }
        return Optional.empty();
    }
}
