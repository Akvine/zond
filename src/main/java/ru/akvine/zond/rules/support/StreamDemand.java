package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Число вызовов обработчика, нужных терминальной операции. Неизвестный путь оставляет риск повторения. */
public record StreamDemand(Reason reason, MethodCallExpr terminal) {
    public enum Reason {
        SIZE_ONLY, ZERO_LIMIT, EMPTY_INPUT, FIRST_ELEMENT, UNKNOWN
    }

    private static final StreamDemand UNKNOWN = new StreamDemand(Reason.UNKNOWN, null);
    private static final Set<String> ACTIONS = Set.of("peek", "map", "mapToObj", "mapToInt", "mapToLong",
            "mapToDouble", "flatMap", "flatMapToInt", "flatMapToLong", "flatMapToDouble", "filter", "takeWhile",
            "dropWhile", "mapMulti", "mapMultiToInt", "mapMultiToLong", "mapMultiToDouble");
    private static final int MAX_LINKS = 32;

    public boolean skipped() {
        return reason == Reason.SIZE_ONLY || reason == Reason.ZERO_LIMIT || reason == Reason.EMPTY_INPUT;
    }

    /** Проверяется после обычного поиска цикла. Внешний цикл сохраняет повторяемость даже при findFirst. */
    public static boolean mayRepeat(Node site, int targetJava) {
        Set<Node> single = null;
        for (Node node = site; node != null && !(node instanceof BodyDeclaration<?>);
             node = node.getParentNode().orElse(null)) {
            if (!(node instanceof LambdaExpr || node instanceof MethodReferenceExpr)
                    || !(node.getParentNode().orElse(null) instanceof MethodCallExpr operation)) {
                continue;
            }
            StreamDemand demand = at(operation, targetJava);
            if (demand.skipped()) {
                return false;
            }
            if (demand.reason() == Reason.FIRST_ELEMENT) {
                if (single == null) {
                    single = Collections.newSetFromMap(new IdentityHashMap<>());
                }
                single.add(node);
            }
        }
        if (single == null || site instanceof MethodReferenceExpr && !single.contains(site)) {
            return true;
        }
        Node iteration = Loops.enclosingIteration(site).orElse(null);
        while (iteration != null && single.contains(iteration)) {
            iteration = Loops.enclosingIteration(iteration).orElse(null);
        }
        return iteration != null;
    }

    public static StreamDemand at(MethodCallExpr operation, int targetJava) {
        StreamDemand terminal = pipeline(operation, targetJava);
        if (terminal.reason() == Reason.ZERO_LIMIT) {
            return terminal;
        }
        String name = operation.getNameAsString();
        if (operation.getArguments().size() == 1 && operation.getScope().isPresent()
                && (name.equals("forEach") || name.equals("forEachOrdered") || ACTIONS.contains(name))) {
            Expression input = operation.getScope().get();
            if (GuardedSize.sourceAtMost(input, operation, 1)
                    && (LinearSources.isCollection(input) || LinearSources.isMap(input)
                    || TraversalSource.before(operation, null, targetJava) != null)) {
                if (GuardedSize.sourceAtMost(input, operation, 0)) {
                    return new StreamDemand(Reason.EMPTY_INPUT, operation);
                }
                return terminal == UNKNOWN ? new StreamDemand(Reason.FIRST_ELEMENT, operation) : terminal;
            }
        }
        return terminal;
    }

    /** Терминал может пропустить обработчик даже на непустом входе. */
    public static StreamDemand pipeline(MethodCallExpr operation, int targetJava) {
        String name = operation.getNameAsString();
        boolean generator = name.equals("generate") && TraversalSource.origin(operation) != null;
        if ((!generator && (!ACTIONS.contains(name) || operation.getScope().isEmpty())) || operation.getArguments().size() != 1) {
            return UNKNOWN;
        }
        boolean oneToOne = generator || StreamCountTraversal.preserves(name);
        boolean sized = !generator && oneToOne && (targetJava == 0 || targetJava >= 9);
        boolean sorted = false;
        MethodCallExpr zero = null;
        MethodCallExpr one = null;
        Boolean parallel = null;
        MethodCallExpr current = operation;
        for (int step = 0; step < MAX_LINKS; step++) {
            MethodCallExpr next = nextCall(current);
            if (next == null) {
                return UNKNOWN;
            }
            current = next;
            String method = next.getNameAsString();
            if (!TraversalSource.stage(method)) {
                boolean count = method.equals("count") && next.getArguments().isEmpty();
                boolean first = method.equals("findFirst") || method.equals("findAny");
                if (zero == null && one == null && !(count && sized || first && oneToOne)) {
                    return UNKNOWN;
                }
                TraversalSource source = generator ? new TraversalSource(false, Boolean.TRUE.equals(parallel))
                        : TraversalSource.before(operation, parallel, targetJava);
                if (source == null) {
                    return UNKNOWN;
                }
                if (zero != null && !source.parallel()) {
                    return new StreamDemand(Reason.ZERO_LIMIT, zero);
                }
                if (count && sized && source.sized() && (!source.parallel() || !sorted)) {
                    return new StreamDemand(Reason.SIZE_ONLY, next);
                }
                if (one != null && !source.parallel()) {
                    return new StreamDemand(Reason.FIRST_ELEMENT, one);
                }
                if (first && oneToOne && !source.parallel()) {
                    return new StreamDemand(Reason.FIRST_ELEMENT, next);
                }
                return UNKNOWN;
            }
            if (method.equals("sequential") || method.equals("parallel")) {
                parallel = method.equals("parallel");
            }
            if (method.equals("limit") && !sorted && next.getArguments().size() == 1
                    && IterationBounds.nonNegative(next.getArgument(0)) == 0) {
                zero = next;
            }
            if (method.equals("limit") && oneToOne && next.getArguments().size() == 1
                    && IterationBounds.nonNegative(next.getArgument(0)) == 1) {
                one = next;
            }
            sorted |= method.equals("sorted");
            sized &= TraversalSource.keepsSize(method, targetJava);
            oneToOne &= !sorted && StreamCountTraversal.preserves(method)
                    && (!method.equals("skip") || next.getArguments().size() == 1
                    && IterationBounds.nonNegative(next.getArgument(0)) == 0);
        }
        return UNKNOWN;
    }

    public static MethodCallExpr nextCall(Expression input) {
        Node node = input;
        for (int depth = 0; depth < MAX_LINKS; depth++) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof MethodCallExpr call) {
                return call.getScope().orElse(null) == node ? call : null;
            }
            if (parent instanceof EnclosedExpr) {
                node = parent;
            } else if (parent instanceof VariableDeclarator variable
                    && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
                node = singleRead(variable);
                if (node == null) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return null;
    }

    /** При нескольких использованиях или передаче наружу неизвестно, каким способом запустят конвейер. */
    public static NameExpr singleRead(VariableDeclarator variable) {
        Node scope = Nodes.localBindingScope(variable).orElse(null);
        if (scope == null || ConstantValues.isReassigned(variable)) {
            return null;
        }
        NameExpr only = null;
        String name = variable.getNameAsString();
        for (NameExpr use : scope.findAll(NameExpr.class, reference -> reference.getNameAsString().equals(name))) {
            if (LocalTypes.findDeclaration(use).orElse(null) == variable) {
                if (only != null) {
                    return null;
                }
                only = use;
            }
        }
        return only;
    }
}
