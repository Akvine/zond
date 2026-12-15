package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.flow.IntegralRange;

import java.util.Optional;
import java.util.Set;

public final class ShiftBounds {
    private static final Set<String> TYPES = Set.of("byte", "short", "char", "int", "long");

    private ShiftBounds() {
    }

    public static Optional<Long> constant(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof FieldAccessExpr field && field.getNameAsString().equals("SIZE")) {
            String owner = field.getScope().toString();
            if (LocalTypes.findDeclaration(field.getScope()).isPresent()
                    || ProjectDeclarations.of(value).find(owner, value).isPresent()
                    || value.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(item -> item.getNameAsString().endsWith("." + owner)
                            && !item.getNameAsString().equals("java.lang." + owner))) {
                return Optional.empty();
            }
            return switch (owner) {
                case "Integer", "java.lang.Integer" -> Optional.of((long) Integer.SIZE);
                case "Long", "java.lang.Long" -> Optional.of((long) Long.SIZE);
                default -> Optional.empty();
            };
        }
        return ConstantValues.evaluate(value).filter(Long.class::isInstance).map(Long.class::cast);
    }

    public static boolean outsideWidth(Expression amount, int width) {
        Expression variable = Nodes.unwrap(amount);
        if (!variable.isNameExpr()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(variable).orElse(null);
        if (!(declared instanceof Parameter) && !(declared instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        String type = LocalTypes.typeOf(variable).orElse("");
        if (!TYPES.contains(type)) {
            return false;
        }
        IntegralRange domain = IntegralRange.type(type);
        IntegralRange valid = IntegralRange.of(0, width - 1, false);
        if (ConstantValues.isReassigned(declared)) {
            // Записи вне текущего if не отменяют повторную проверку значения в условии.
            IfStmt branch = amount.findAncestor(IfStmt.class).orElse(null);
            if (branch == null || Nodes.isInside(amount, branch.getCondition()) || writes(branch, declared)) {
                return false;
            }
            return Guards.implies(branch.getCondition(), Nodes.isInside(amount, branch.getThenStmt()),
                    (condition, truth) -> excludesValidDistances(condition, truth, declared, domain, valid));
        }
        return Guards.isProven(amount, (condition, truth) ->
                excludesValidDistances(condition, truth, declared, domain, valid), call -> false);
    }

    public static boolean writes(IfStmt branch, Node declared) {
        if (branch.findFirst(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(Nodes.unwrap(assignment.getTarget())).orElse(null) == declared).isPresent()) {
            return true;
        }
        return branch.findFirst(UnaryExpr.class, operation -> switch (operation.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT ->
                    LocalTypes.findDeclaration(Nodes.unwrap(operation.getExpression())).orElse(null) == declared;
            default -> false;
        }).isPresent();
    }

    public static boolean excludesValidDistances(Expression condition, boolean truth, Node declared,
                                                  IntegralRange domain, IntegralRange valid) {
        if (!(condition instanceof BinaryExpr relation)) {
            return false;
        }
        Expression left = Nodes.unwrap(relation.getLeft());
        Expression right = Nodes.unwrap(relation.getRight());
        Operator op = relation.getOperator();
        Expression bound;
        if (LocalTypes.findDeclaration(left).orElse(null) == declared) {
            bound = right;
        } else if (LocalTypes.findDeclaration(right).orElse(null) == declared) {
            bound = left;
            op = reverse(op);
        } else {
            return false;
        }
        Optional<Long> number = constant(bound);
        if (number.isEmpty()) {
            return false;
        }
        IntegralRange limit = IntegralRange.constant(number.get(), true);
        IntegralRange possible = domain.restrict(truth ? op : negate(op), limit);
        return possible != null && !possible.overlaps(valid);
    }

    public static Operator reverse(Operator op) {
        return switch (op) {
            case LESS -> Operator.GREATER;
            case LESS_EQUALS -> Operator.GREATER_EQUALS;
            case GREATER -> Operator.LESS;
            case GREATER_EQUALS -> Operator.LESS_EQUALS;
            default -> op;
        };
    }

    public static Operator negate(Operator op) {
        return switch (op) {
            case EQUALS -> Operator.NOT_EQUALS;
            case NOT_EQUALS -> Operator.EQUALS;
            case LESS -> Operator.GREATER_EQUALS;
            case LESS_EQUALS -> Operator.GREATER;
            case GREATER -> Operator.LESS_EQUALS;
            case GREATER_EQUALS -> Operator.LESS;
            default -> op;
        };
    }
}
