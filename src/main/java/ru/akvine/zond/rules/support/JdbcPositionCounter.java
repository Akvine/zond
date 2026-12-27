package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

/** Значение локального индекса непосредственно перед каждым сеттером. Ветвление прекращает точный расчёт. */
public final class JdbcPositionCounter {
    private final Map<VariableDeclarator, Map<NameExpr, Integer>> positions = new IdentityHashMap<>();

    public Optional<Long> position(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value instanceof BinaryExpr binary) {
            if (binary.getOperator() != BinaryExpr.Operator.PLUS && binary.getOperator() != BinaryExpr.Operator.MINUS) {
                return Optional.empty();
            }
            Integer delta = NumericTypes.intConstant(binary.getRight()).orElse(null);
            if (delta == null) {
                return Optional.empty();
            }
            int offset = binary.getOperator() == BinaryExpr.Operator.PLUS ? delta : -delta;
            return counter(Nodes.unwrap(binary.getLeft())).map(index -> (long) (index + offset));
        }
        return counter(value).map(Integer::longValue);
    }

    private Optional<Integer> counter(Expression argument) {
        Expression target = argument instanceof UnaryExpr unary && change(unary) != 0
                ? Nodes.unwrap(unary.getExpression()) : argument;
        if (!(target instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator variable)
                || !variable.getType().asString().equals("int")
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return Optional.empty();
        }
        return Optional.ofNullable(positions.computeIfAbsent(variable, this::trace).get(name));
    }

    private Map<NameExpr, Integer> trace(VariableDeclarator variable) {
        Map<NameExpr, Integer> values = new IdentityHashMap<>();
        Integer current = variable.getInitializer().flatMap(NumericTypes::intConstant).orElse(null);
        ExpressionStmt declaration = variable.findAncestor(ExpressionStmt.class).orElse(null);
        if (current == null || declaration == null
                || !(declaration.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return values;
        }
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (!variable.getNameAsString().equals(use.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != variable) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof EnclosedExpr) {
                break;
            }
            if (parent instanceof AssignExpr assignment && assignment.getTarget() == use) {
                Integer number = NumericTypes.intConstant(assignment.getValue()).orElse(null);
                if (number == null || !statement(assignment, block)) {
                    break;
                }
                current = switch (assignment.getOperator()) {
                    case PLUS -> current + number;
                    case MINUS -> current - number;
                    case ASSIGN -> number;
                    default -> null;
                };
                if (current == null) {
                    break;
                }
            } else if (parent instanceof UnaryExpr unary && change(unary) != 0) {
                if (!statement(unary, block) && !setterArgument(unary, block)) {
                    break;
                }
                int next = current + change(unary);
                values.put(use, unary.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                        || unary.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT ? next : current);
                current = next;
            } else if (use.findAncestor(ExpressionStmt.class)
                    .filter(statement -> statement.getParentNode().orElse(null) == block).isPresent()) {
                values.put(use, current);
            }
        }
        return values;
    }

    private boolean setterArgument(UnaryExpr unary, BlockStmt block) {
        return unary.getParentNode().orElse(null) instanceof MethodCallExpr call
                && StatementBindings.jdbcParameter(call.getNameAsString())
                && !call.getArguments().isEmpty() && call.getArgument(0) == unary && statement(call, block);
    }

    private boolean statement(Expression expression, BlockStmt block) {
        return expression.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) == block;
    }

    private int change(UnaryExpr unary) {
        return switch (unary.getOperator()) {
            case PREFIX_INCREMENT, POSTFIX_INCREMENT -> 1;
            case PREFIX_DECREMENT, POSTFIX_DECREMENT -> -1;
            default -> 0;
        };
    }
}
