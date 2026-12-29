package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

/** Доказанные константы одного вызова. Неизвестный флаг не отсекает ни одну ветку. */
public final class ArgumentFacts {
    private static final int MAX_DEPTH = 10;
    private final Map<Parameter, Object> values = new IdentityHashMap<>();

    public void bind(Parameter parameter, Object value) {
        if (!ConstantValues.isReassigned(parameter)) {
            values.put(parameter, value);
        }
    }

    public Optional<Object> constant(Expression input) {
        return resolve(input, 0);
    }

    public Optional<Object> resolve(Expression input, int depth) {
        if (depth > MAX_DEPTH) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(input);
        if (!values.isEmpty()) {
            if (value.isNameExpr()) {
                Expression initial = LocalTypes.initialExpression(value);
                if (initial != value) {
                    return resolve(initial, depth + 1);
                }
                Node declaration = LocalTypes.findDeclaration(value).orElse(null);
                if (declaration instanceof Parameter parameter && values.containsKey(parameter)) {
                    return Optional.of(values.get(parameter));
                }
            }
            if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                return resolve(unary.getExpression(), depth + 1).filter(Boolean.class::isInstance)
                        .map(known -> !((Boolean) known));
            }
            if (value instanceof BinaryExpr binary) {
                Object left = resolve(binary.getLeft(), depth + 1).orElse(null);
                Object right = resolve(binary.getRight(), depth + 1).orElse(null);
                if (left instanceof Boolean a && right instanceof Boolean b) {
                    return switch (binary.getOperator()) {
                        case AND -> Optional.of(a && b);
                        case OR -> Optional.of(a || b);
                        case EQUALS -> Optional.of(a.equals(b));
                        case NOT_EQUALS -> Optional.of(!a.equals(b));
                        default -> Optional.empty();
                    };
                }
            }
        }
        return ConstantValues.evaluate(value);
    }

    public Optional<Boolean> condition(Expression input) {
        return constant(input).filter(Boolean.class::isInstance).map(Boolean.class::cast);
    }

    public ArgumentFacts invoke(MethodCallExpr site, MethodDeclaration target) {
        ArgumentFacts nested = new ArgumentFacts();
        int size = Math.min(site.getArguments().size(), target.getParameters().size());
        for (int i = 0; i < size; i++) {
            Parameter parameter = target.getParameter(i);
            if (!parameter.isVarArgs()) {
                constant(site.getArgument(i)).ifPresent(value -> nested.bind(parameter, value));
            }
        }
        return nested;
    }

    public boolean reachable(Node site, Node boundary) {
        if (ConstantValues.isUnreachable(site, boundary, this::condition)) {
            return false;
        }
        Node child = site;
        while (child != boundary && child.getParentNode().isPresent()) {
            Node parent = child.getParentNode().get();
            if (parent instanceof BlockStmt block && exitsBefore(block, child)) {
                return false;
            }
            child = parent;
        }
        return true;
    }

    public boolean exitsBefore(BlockStmt block, Node site) {
        for (Statement statement : block.getStatements()) {
            if (statement == site) {
                break;
            }
            if (statement instanceof IfStmt guard) {
                Optional<Boolean> known = condition(guard.getCondition());
                if (known.isPresent()) {
                    Statement chosen = known.get() ? guard.getThenStmt() : guard.getElseStmt().orElse(null);
                    if (chosen != null && TaskSignals.exits(chosen)) {
                        return true;
                    }
                }
            } else if (statement.isThrowStmt() || statement.isReturnStmt()) {
                return true;
            }
        }
        return false;
    }
}
