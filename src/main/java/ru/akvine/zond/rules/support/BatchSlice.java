package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForStmt;

import java.util.Optional;
import java.util.Set;

/** Связывает границы конкретного среза с шагом цикла. Срез в соседнем выражении ничего не доказывает. */
public record BatchSlice(ForStmt loop, Node counter, Expression step, boolean multiple) {
    private static final Set<String> LISTS = Set.of("List", "ArrayList", "LinkedList", "Vector",
            "CopyOnWriteArrayList", "AbstractList", "Stack");
    private static final DataKey<Boolean> INDEXED_READ = new DataKey<>() {};
    private static final DataKey<Optional<BatchSlice>> INDEX = new DataKey<>() {};

    public static Optional<BatchSlice> of(ForStmt loop) {
        synchronized (loop) {
            if (loop.containsData(INDEX)) {
                return loop.getData(INDEX);
            }
        }
        Optional<BatchSlice> slice = find(loop);
        synchronized (loop) {
            loop.setData(INDEX, slice);
        }
        return slice;
    }

    public static Optional<BatchSlice> find(ForStmt loop) {
        for (Expression update : loop.getUpdate()) {
            if (!(update instanceof AssignExpr assignment) || !(assignment.getTarget() instanceof NameExpr name)) {
                continue;
            }
            Node counter = LocalTypes.findDeclaration(name).orElse(null);
            if (counter == null) {
                continue;
            }
            Expression step = switch (assignment.getOperator()) {
                case PLUS -> Nodes.unwrap(assignment.getValue());
                case ASSIGN -> increment(assignment.getValue(), counter);
                default -> null;
            };
            if (step == null) {
                continue;
            }
            Long amount = ConstantOperations.number(step);
            if (amount == null && LocalTypes.findDeclaration(step).isEmpty()) {
                continue;
            }
            BatchSlice slice = new BatchSlice(loop, counter, step, amount == null || amount > 1);
            if (loop.getBody().findFirst(MethodCallExpr.class, slice::matches).isPresent()) {
                return Optional.of(slice);
            }
        }
        return Optional.empty();
    }

    /** Индекс фактически используется при чтении элемента списка, даже если его назвали page или offset. */
    public static boolean indexesList(ForStmt loop) {
        synchronized (loop) {
            if (loop.containsData(INDEXED_READ)) {
                return loop.getData(INDEXED_READ);
            }
        }
        boolean found = usesCounter(loop);
        synchronized (loop) {
            loop.setData(INDEXED_READ, found);
        }
        return found;
    }

    public static boolean usesCounter(ForStmt loop) {
        for (Expression update : loop.getUpdate()) {
            Expression target;
            if (update instanceof AssignExpr assignment) {
                target = assignment.getTarget();
            } else if (update instanceof UnaryExpr unary && (unary.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                    || unary.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT)) {
                target = unary.getExpression();
            } else {
                continue;
            }
            Node declared = LocalTypes.findDeclaration(target).orElse(null);
            if (declared != null && loop.getBody().findFirst(MethodCallExpr.class, call ->
                    (call.getNameAsString().equals("subList") && call.getArguments().size() == 2
                            || call.getNameAsString().equals("get") && call.getArguments().size() == 1)
                            && LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) == declared
                            && call.getScope().filter(scope -> LibraryTypes.matches(Nodes.unwrap(scope), LISTS)).isPresent()
            ).isPresent()) {
                return true;
            }
        }
        return false;
    }

    public static Expression increment(Expression value, Node counter) {
        if (!(Nodes.unwrap(value) instanceof BinaryExpr plus) || plus.getOperator() != BinaryExpr.Operator.PLUS) {
            return null;
        }
        if (LocalTypes.findDeclaration(plus.getLeft()).orElse(null) == counter) {
            return Nodes.unwrap(plus.getRight());
        }
        if (LocalTypes.findDeclaration(plus.getRight()).orElse(null) == counter) {
            return Nodes.unwrap(plus.getLeft());
        }
        return null;
    }

    public boolean matches(MethodCallExpr call) {
        if (!call.getNameAsString().equals("subList") || call.getArguments().size() != 2 || call.getScope().isEmpty()
                || LocalTypes.findDeclaration(call.getArgument(0)).orElse(null) != counter
                || !LibraryTypes.matches(Nodes.unwrap(call.getScope().get()), LISTS)) {
            return false;
        }
        Expression end = LocalTypes.initialExpression(call.getArgument(1));
        if (end instanceof MethodCallExpr cap && cap.getNameAsString().equals("min")
                && cap.getArguments().size() == 2 && LibrarySymbols.on(cap, "java.lang.Math")) {
            Expression list = Nodes.unwrap(call.getScope().get());
            return sameStep(cap.getArgument(0)) && sizeOf(cap.getArgument(1), list)
                    || sameStep(cap.getArgument(1)) && sizeOf(cap.getArgument(0), list);
        }
        return sameStep(end);
    }

    public boolean sizeOf(Expression limit, Expression list) {
        if (!(LocalTypes.initialExpression(limit) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("size") || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Node declared = LocalTypes.aliasRoot(list).orElse(null);
        return declared != null && declared == LocalTypes.aliasRoot(call.getScope().get()).orElse(null);
    }

    public boolean sameStep(Expression bound) {
        Expression amount = increment(LocalTypes.initialExpression(bound), counter);
        if (amount == null) {
            return false;
        }
        Long constant = ConstantOperations.number(step);
        if (constant != null) {
            return constant.equals(ConstantOperations.number(amount));
        }
        Node declared = LocalTypes.findDeclaration(step).orElse(null);
        return declared != null && !ConstantValues.isReassigned(declared)
                && LocalTypes.findDeclaration(amount).orElse(null) == declared;
    }
}
