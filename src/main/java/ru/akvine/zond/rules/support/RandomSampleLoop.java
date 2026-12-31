package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.WhileStmt;

import java.util.Optional;
import java.util.Set;

/** Если цикл ждёт размера Set, повторы отбрасываются даже без явной проверки результата add. */
public final class RandomSampleLoop {
    private static final Set<String> SET_TYPES = Set.of(
            "Set", "HashSet", "LinkedHashSet", "SortedSet", "TreeSet", "NavigableSet");
    private static final Set<String> GENERATORS = Set.of(
            "Random", "RandomGenerator", "SplittableRandom", "ThreadLocalRandom", "SecureRandom");

    private RandomSampleLoop() {
    }

    public static Optional<Node> retrying(MethodCallExpr add) {
        if (!"add".equals(add.getNameAsString()) || add.getArguments().size() != 1 || add.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression set = add.getScope().get();
        if (LocalTypes.typeOf(set).filter(SET_TYPES::contains)
                .filter(name -> LibraryTypes.compatible(set, name, "java.util." + name)).isEmpty()) {
            return Optional.empty();
        }
        Node loop = Loops.enclosingIteration(add).orElse(null);
        if (loop == null || !waitsForSize(loop, set)
                || loop.findFirst(BreakStmt.class, statement -> Loops.enclosingIteration(statement).orElse(null) == loop)
                        .isPresent()) {
            return Optional.empty();
        }
        return randomValue(add.getArgument(0), loop) ? Optional.of(loop) : Optional.empty();
    }

    private static boolean waitsForSize(Node loop, Expression set) {
        Expression condition = switch (loop) {
            case WhileStmt statement -> statement.getCondition();
            case DoStmt statement -> statement.getCondition();
            case ForStmt statement -> statement.getCompare().orElse(null);
            default -> null;
        };
        if (condition == null || !(Nodes.unwrap(condition) instanceof BinaryExpr comparison)) {
            return false;
        }
        return switch (comparison.getOperator()) {
            case LESS, LESS_EQUALS -> comparesSize(comparison.getLeft(), comparison.getRight(), set);
            case GREATER, GREATER_EQUALS -> comparesSize(comparison.getRight(), comparison.getLeft(), set);
            default -> false;
        };
    }

    private static boolean comparesSize(Expression first, Expression second, Expression set) {
        if (!(Nodes.unwrap(first) instanceof MethodCallExpr call) || !"size".equals(call.getNameAsString())
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Node declaration = LocalTypes.findDeclaration(set).orElse(null);
        Expression limit = Nodes.unwrap(second);
        return declaration != null && LocalTypes.findDeclaration(call.getScope().get()).orElse(null) == declaration
                && !(limit.isIntegerLiteralExpr() && Set.of("0", "1").contains(limit.asIntegerLiteralExpr().getValue()));
    }

    private static boolean randomValue(Expression value, Node loop) {
        Expression current = Nodes.unwrap(value);
        for (int step = 0; step < 4; step++) {
            if (current instanceof MethodCallExpr call) {
                if (Evidence.named(call, "nextInt", "nextLong") && !call.getArguments().isEmpty()) {
                    return call.getScope().filter(RandomSampleLoop::generator).isPresent();
                }
                if (!call.getNameAsString().equals("get") || call.getArguments().size() != 1) {
                    return false;
                }
                current = Nodes.unwrap(call.getArgument(0));
            } else if (current instanceof ArrayAccessExpr access) {
                current = Nodes.unwrap(access.getIndex());
            } else if (current.isNameExpr()) {
                Expression initial = LocalTypes.stableLocal(current)
                        .filter(variable -> Nodes.isInside(variable, loop))
                        .flatMap(variable -> variable.getInitializer()).orElse(null);
                if (initial == null) {
                    return false;
                }
                current = Nodes.unwrap(initial);
            } else {
                return false;
            }
        }
        return false;
    }

    public static boolean generator(Expression value) {
        if (value instanceof MethodCallExpr current && current.getArguments().isEmpty()) {
            if (current.getNameAsString().equals("current")) {
                return LibrarySymbols.on(current, "java.util.concurrent.ThreadLocalRandom");
            }
            if (current.getNameAsString().equals("getDefault")) {
                return LibrarySymbols.on(current, "java.util.random.RandomGenerator");
            }
        }
        String name = LocalTypes.typeOf(value).orElse("");
        if (!GENERATORS.contains(name)) {
            return false;
        }
        String owner = switch (name) {
            case "RandomGenerator" -> "java.util.random.RandomGenerator";
            case "ThreadLocalRandom" -> "java.util.concurrent.ThreadLocalRandom";
            case "SecureRandom" -> "java.security.SecureRandom";
            default -> "java.util." + name;
        };
        return LibraryTypes.compatible(value, name, owner);
    }
}
