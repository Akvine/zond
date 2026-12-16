package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.flow.IntegralRange;

import java.util.Set;

/** Сравнивает диапазон промежуточного результата над int с тем же вычислением в long. */
public final class IntWidening {
    public static final Set<Operator> ARITHMETIC = Set.of(Operator.PLUS, Operator.MINUS,
            Operator.MULTIPLY, Operator.DIVIDE, Operator.REMAINDER);
    private final boolean realTarget;
    private BinaryExpr overflow;

    public IntWidening(boolean realTarget) {
        this.realTarget = realTarget;
    }

    public BinaryExpr overflow() {
        return overflow;
    }

    public IntegralRange evaluate(Expression expression) {
        if (realTarget && expression instanceof BinaryExpr binary) {
            // В формуле double ratio = product / 2.0 расширяется уже готовый product.
            // Проверяем только ближайшее неизменяемое локальное определение.
            checkIntermediate(binary.getLeft(), binary.getRight());
            checkIntermediate(binary.getRight(), binary.getLeft());
        }
        return evaluate(expression, true, true);
    }

    public void checkIntermediate(Expression operand, Expression other) {
        Expression reference = Nodes.unwrap(operand);
        Expression wide = Nodes.unwrap(other);
        if (!reference.isNameExpr() || !wide.isDoubleLiteralExpr()
                && !(wide.isCastExpr() && wide.asCastExpr().getType().isPrimitiveType()
                && Set.of("float", "double").contains(wide.asCastExpr().getType().asString()))) {
            return;
        }
        LocalTypes.stableLocal(reference)
                .filter(variable -> variable.getType().asString().equals("int"))
                .flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap)
                .filter(value -> value instanceof BinaryExpr product && product.getOperator() == Operator.MULTIPLY)
                .ifPresent(value -> evaluate(value, false, true));
    }

    public IntegralRange evaluate(Expression expression, boolean root, boolean term) {
        Expression value = Nodes.unwrap(expression);
        if (!(value instanceof BinaryExpr binary)) {
            return operand(value);
        }
        Operator op = binary.getOperator();
        if (!ARITHMETIC.contains(op) && op != Operator.BINARY_AND) {
            return null;
        }
        // В вещественной формуле рассматриваем отдельные слагаемые и числитель.
        // Вложенные целочисленные поправки к коэффициентам могут иметь свои ограничения.
        boolean additive = term && (op == Operator.PLUS || op == Operator.MINUS);
        IntegralRange left = evaluate(binary.getLeft(), false, additive || term && (op == Operator.DIVIDE
                || productChain(op, binary.getLeft())));
        IntegralRange right = evaluate(binary.getRight(), false, additive || term && productChain(op, binary.getRight()));
        if (left == null || right == null) {
            return null;
        }
        // При вычислении вещественной величины важен и сдвиг на константу,
        // например double next = count + 1 при count == Integer.MAX_VALUE.
        boolean offset = root && realTarget && (op == Operator.PLUS || op == Operator.MINUS)
                && (left.single() || right.single());
        boolean product = op == Operator.MULTIPLY && (!realTarget || term);
        if (overflow == null && (product || offset) && mayOverflow(binary, left, right)) {
            overflow = binary;
        }
        return left.arithmetic(op, right);
    }

    public boolean productChain(Operator op, Expression operand) {
        return op == Operator.MULTIPLY && Nodes.unwrap(operand) instanceof BinaryExpr binary
                && binary.getOperator() == Operator.MULTIPLY;
    }

    public IntegralRange operand(Expression value) {
        IntegralRange limit = primitiveLimit(value);
        if (limit != null) {
            return limit.wide() ? null : limit;
        }
        String type = LocalTypes.typeOf(value).orElse("");
        boolean length = value instanceof FieldAccessExpr field && field.getNameAsString().equals("length");
        boolean size = value instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && (call.getNameAsString().equals("length") || call.getNameAsString().equals("size"));
        if ((length || size) && (type.isEmpty() || type.equals("int"))) {
            return IntegralRange.of(0, Integer.MAX_VALUE, false);
        }
        IntegralRange range = switch (type) {
            case "int", "Integer" -> IntegralRange.full(false);
            case "short", "Short" -> IntegralRange.type("short");
            case "byte", "Byte" -> IntegralRange.type("byte");
            case "char", "Character" -> IntegralRange.type("char");
            default -> null;
        };
        if (range == null) {
            return null;
        }
        return ShiftBounds.constant(value).map(n -> IntegralRange.constant(n, false)).orElse(range);
    }

    public static IntegralRange primitiveLimit(Expression expression) {
        if (!(expression instanceof FieldAccessExpr field)
                || !field.getNameAsString().equals("MAX_VALUE") && !field.getNameAsString().equals("MIN_VALUE")) {
            return null;
        }
        String owner = field.getScope().toString();
        if (LocalTypes.findDeclaration(field.getScope()).isPresent()
                || ProjectDeclarations.of(expression).find(owner, expression).isPresent()
                || expression.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> item.getNameAsString().endsWith("." + owner)
                        && !item.getNameAsString().equals("java.lang." + owner))) {
            return null;
        }
        return IntegralRange.limit(owner, field.getNameAsString());
    }

    public boolean mayOverflow(BinaryExpr expression, IntegralRange left, IntegralRange right) {
        Operator op = expression.getOperator();
        IntegralRange mathematical = left.cast("long").arithmetic(op, right.cast("long"));
        if (fits(mathematical, true) && fits(mathematical, false)) {
            return false;
        }
        if (left.single() == right.single()) {
            return true;
        }
        Expression variable = Nodes.unwrap(left.single() ? expression.getRight() : expression.getLeft());
        Node declaration = LocalTypes.findDeclaration(variable).orElse(null);
        if (declaration == null || declaration instanceof VariableDeclarator v
                && v.getParentNode().orElse(null) instanceof FieldDeclaration
                || ConstantValues.isReassigned(declaration)) {
            return true;
        }
        // Верхняя и нижняя границы могут следовать из разных частей одного &&.
        GuardedOperation check = new GuardedOperation(declaration, op, left, right);
        return !fits(mathematical, true) && !check.bounded(expression, true)
                || !fits(mathematical, false) && !check.bounded(expression, false);
    }

    public static boolean fits(IntegralRange result, boolean upper) {
        return upper ? result.max() <= Integer.MAX_VALUE : result.min() >= Integer.MIN_VALUE;
    }

    public record GuardedOperation(Node declaration, Operator op, IntegralRange left, IntegralRange right) {
        public boolean bounded(BinaryExpr expression, boolean upper) {
            return Guards.isProven(expression, (condition, truth) -> safe(condition, truth, upper), call -> false);
        }

        public boolean safe(Expression condition, boolean truth, boolean upper) {
            if (!(condition instanceof BinaryExpr comparison)) {
                return false;
            }
            Operator relation = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
            Expression bound;
            if (LocalTypes.findDeclaration(Nodes.unwrap(comparison.getLeft())).orElse(null) == declaration) {
                bound = comparison.getRight();
            } else if (LocalTypes.findDeclaration(Nodes.unwrap(comparison.getRight())).orElse(null) == declaration) {
                bound = comparison.getLeft();
                relation = ShiftBounds.reverse(relation);
            } else {
                return false;
            }
            IntegralRange constant = boundValue(bound);
            if (constant == null || !constant.single()) {
                return false;
            }
            IntegralRange variable = left.single() ? right : left;
            IntegralRange restricted = variable.restrict(relation, constant);
            if (restricted == null) {
                return false;
            }
            IntegralRange result = left.single() ? left.cast("long").arithmetic(op, restricted)
                    : restricted.arithmetic(op, right.cast("long"));
            return fits(result, upper);
        }

        // Типичный предохранитель при переводе единиц измерения — count <= Integer.MAX_VALUE / factor.
        public IntegralRange boundValue(Expression bound) {
            Expression value = Nodes.unwrap(bound);
            if (value instanceof BinaryExpr binary && ARITHMETIC.contains(binary.getOperator())) {
                IntegralRange limit = primitiveLimit(Nodes.unwrap(binary.getLeft()));
                if (limit != null) {
                    Long factor = ShiftBounds.constant(binary.getRight()).orElse(null);
                    if (factor != null) {
                        IntegralRange argument = IntegralRange.constant(factor, !ConstantValues.intWidth(binary.getRight()));
                        return limit.arithmetic(binary.getOperator(), argument);
                    }
                }
            }
            return ShiftBounds.constant(value).map(n -> IntegralRange.constant(n, true))
                    .orElseGet(() -> primitiveLimit(value));
        }
    }
}
