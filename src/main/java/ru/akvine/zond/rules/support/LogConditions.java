package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.BranchConditions.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Условия, при которых операция над записью выполняется на пути к log(). */
public final class LogConditions {
    public static final List<Path> ALWAYS = List.of(Path.ANY);
    private static final int MAX_PATHS = 16;
    private static final int MAX_DEPTH = 10;
    private final BranchConditions conditions = new BranchConditions();
    private final MessageArguments context;
    private boolean incomplete;

    public LogConditions(MessageArguments context) {
        this.context = context;
    }

    public boolean incomplete() {
        return incomplete;
    }

    public List<Path> at(Node site, Node scope, CallFrame frame) {
        List<Path> paths = ALWAYS;
        for (Node child = site; child != scope && child.getParentNode().isPresent() && !paths.isEmpty();) {
            Node parent = child.getParentNode().get();
            if (parent instanceof IfStmt branch && child != branch.getCondition()) {
                paths = both(paths, when(branch.getCondition(), child == branch.getThenStmt(), frame, 0));
            } else if (parent instanceof BlockStmt block) {
                paths = before(block, child, paths, frame);
            }
            child = parent;
        }
        return paths;
    }

    public List<Path> before(BlockStmt block, Node site, List<Path> paths, CallFrame frame) {
        for (Statement statement : block.getStatements()) {
            if (statement == site || paths.isEmpty()) {
                break;
            }
            if (statement instanceof IfStmt branch) {
                boolean thenExits = Guards.alwaysExits(branch.getThenStmt());
                boolean elseExits = branch.getElseStmt().filter(Guards::alwaysExits).isPresent();
                if (thenExits != elseExits) {
                    paths = both(paths, when(branch.getCondition(), !thenExits, frame, 0));
                }
            }
        }
        return paths;
    }

    public List<Path> when(Expression expression, boolean truth, CallFrame frame, int depth) {
        Expression test = Nodes.unwrap(expression);
        Optional<Boolean> known = frame.outer() == null ? context.condition(test) : frame.facts().condition(test);
        if (known.isPresent()) {
            return truth == known.get() ? ALWAYS : List.of();
        }
        if (depth >= MAX_DEPTH) {
            incomplete = true;
            return ALWAYS;
        }
        if (test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return when(unary.getExpression(), !truth, frame, depth + 1);
        }
        if (test instanceof BinaryExpr relation && (relation.getOperator() == BinaryExpr.Operator.AND
                || relation.getOperator() == BinaryExpr.Operator.OR)) {
            List<Path> left = when(relation.getLeft(), truth, frame, depth + 1);
            List<Path> right = when(relation.getRight(), truth, frame, depth + 1);
            if (truth == (relation.getOperator() == BinaryExpr.Operator.AND)) {
                return both(left, right);
            }
            if (left.size() + right.size() > MAX_PATHS) {
                incomplete = true;
                return ALWAYS;
            }
            List<Path> either = new ArrayList<>(left);
            either.addAll(right);
            return either;
        }
        Path path = conditions.assume(test, truth, frame);
        if (path == Path.ANY) {
            Path flag = conditions.flag(frame, test);
            path = truth ? flag : flag.opposite();
            if (path == Path.ANY) {
                incomplete = true;
            }
        }
        return path == null ? List.of() : List.of(path);
    }

    public List<Path> both(List<Path> first, List<Path> second) {
        if (first == ALWAYS || second.isEmpty()) {
            return second;
        }
        if (second == ALWAYS || first.isEmpty()) {
            return first;
        }
        List<Path> result = new ArrayList<>();
        for (Path left : first) {
            for (Path right : second) {
                Path merged = left.merge(right);
                if (merged != null && !result.contains(merged)) {
                    if (result.size() == MAX_PATHS) {
                        incomplete = true;
                        return ALWAYS;
                    }
                    result.add(merged);
                }
            }
        }
        return result;
    }

    public static int bits(List<Path> paths) {
        int mask = 0;
        for (Path path : paths) {
            mask |= path.positive() | path.negative();
        }
        return mask;
    }

    public static boolean matches(List<Path> paths, int state) {
        for (Path path : paths) {
            if ((state & path.positive()) == path.positive() && (state & path.negative()) == 0) {
                return true;
            }
        }
        return false;
    }
}
