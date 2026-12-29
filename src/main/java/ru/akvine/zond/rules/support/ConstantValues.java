package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.nodeTypes.SwitchNode;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.WhileStmt;
import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Значения, известные уже при чтении кода: литералы, арифметика над ними, константа и локальная переменная с
 * таким начальным значением, которой больше ничего не присваивают. По ним видно, какая ветка if, switch и ?:
 * не выполнится никогда: (7 * 18) + num > 200 ? "safe" : param при int num = 106 всегда дает "safe".
 * <p>
 * Промежуточные операции сохраняют тип Java. Для правил готовое целое значение и символ
 * возвращаются как Long, дробное как Double, строки и логические значения без преобразования.
 */
@UtilityClass
public class ConstantValues {
    private static final DataKey<Set<Node>> CHANGED = new DataKey<>() {
    };

    private static final Set<UnaryExpr.Operator> CHANGES = Set.of(UnaryExpr.Operator.PREFIX_INCREMENT,
            UnaryExpr.Operator.PREFIX_DECREMENT, UnaryExpr.Operator.POSTFIX_INCREMENT,
            UnaryExpr.Operator.POSTFIX_DECREMENT);

    /**
     * @return значение выражения, если оно известно без запуска кода
     */
    public Optional<Object> evaluate(Expression expression) {
        return ConstantEvaluator.unbound().value(expression).map(ConstantArithmetic::result);
    }

    /**
     * @return значение условия, если оно известно без запуска кода
     */
    public Optional<Boolean> condition(Expression expression) {
        return evaluate(expression).filter(Boolean.class::isInstance).map(Boolean.class::cast);
    }

    /**
     * @return true, если узел стоит в ветке, которая не выполнится никогда: в ветке if или ?: против известного
     * условия либо в case, до которого switch по известному значению не дойдет
     */
    public boolean isUnreachable(Node node, Node boundary) {
        return isUnreachable(node, boundary, ConstantValues::condition);
    }

    /** Проверяет достижимость при подстановке значений из конкретной точки вызова. */
    public boolean isUnreachable(Node node, Node boundary, Function<Expression, Optional<Boolean>> condition) {
        return isUnreachable(node, boundary, condition, ConstantValues::evaluate);
    }

    public boolean isUnreachable(Node node, Node boundary, Function<Expression, Optional<Boolean>> condition,
                                 Function<Expression, Optional<Object>> value) {
        Node child = node;
        Node parent = node.getParentNode().orElse(null);
        while (parent != null && child != boundary) {
            if (parent instanceof IfStmt branch && branch.getCondition() != child) {
                Optional<Boolean> known = condition.apply(branch.getCondition());
                if (known.isPresent() && known.get() != (branch.getThenStmt() == child)) {
                    return true;
                }
            }
            if (parent instanceof ConditionalExpr branch && branch.getCondition() != child) {
                Optional<Boolean> known = condition.apply(branch.getCondition());
                if (known.isPresent() && known.get() != (branch.getThenExpr() == child)) {
                    return true;
                }
            }
            if (parent instanceof BinaryExpr binary && binary.getRight() == child
                    && shortCircuited(binary, condition)) {
                return true;
            }
            if (parent instanceof WhileStmt loop && loop.getBody() == child
                    && condition.apply(loop.getCondition()).filter(Boolean.FALSE::equals).isPresent()) {
                return true;
            }
            if (parent instanceof ForStmt loop && (loop.getBody() == child || containsUpdate(loop, child))
                    && loop.getCompare().flatMap(condition).filter(Boolean.FALSE::equals).isPresent()) {
                return true;
            }
            if (parent instanceof SwitchEntry entry && entry.getParentNode().orElse(null) instanceof SwitchNode choice
                    && containsStatement(entry, child) && isSkipped(choice, entry, value)) {
                return true;
            }
            child = parent;
            parent = parent.getParentNode().orElse(null);
        }
        return false;
    }

    /**
     * @return true, если оба значения известны и равны; числа и символы сравниваются как числа
     */
    public boolean same(Object left, Object right) {
        if (ConstantArithmetic.numeric(left) && ConstantArithmetic.numeric(right)) {
            return ConstantArithmetic.binary(BinaryExpr.Operator.EQUALS, left, right)
                    .filter(Boolean.TRUE::equals).isPresent();
        }
        return left.equals(right);
    }

    public boolean shortCircuited(BinaryExpr binary, Function<Expression, Optional<Boolean>> condition) {
        return switch (binary.getOperator()) {
            case AND -> condition.apply(binary.getLeft()).filter(Boolean.FALSE::equals).isPresent();
            case OR -> condition.apply(binary.getLeft()).filter(Boolean.TRUE::equals).isPresent();
            default -> false;
        };
    }

    private boolean containsUpdate(ForStmt loop, Node child) {
        return loop.getUpdate().stream().anyMatch(update -> update == child);
    }

    private boolean containsStatement(SwitchEntry entry, Node child) {
        return entry.getStatements().stream().anyMatch(statement -> statement == child);
    }

    private boolean isSkipped(SwitchNode choice, SwitchEntry entry, Function<Expression, Optional<Object>> value) {
        return liveEntries(choice, value.apply(choice.getSelector()))
                .filter(reached -> reached.stream().noneMatch(found -> found == entry)).isPresent();
    }

    /**
     * switch (selector) с известным значением: case, с которого начнется выполнение, и те, куда оно провалится.
     *
     * @return пусто, если значение или метки неизвестны (case RED у enum) и выполниться может любая ветка
     */
    public Optional<List<SwitchEntry>> liveEntries(SwitchNode choice) {
        return liveEntries(choice, evaluate(choice.getSelector()));
    }

    /** Значение селектора может быть известно только в контексте вызывающего метода. */
    public Optional<List<SwitchEntry>> liveEntries(SwitchNode choice, Optional<Object> selector) {
        if (selector.isEmpty()) {
            return Optional.empty();
        }
        List<SwitchEntry> entries = choice.getEntries();
        int start = -1;
        for (int index = 0; index < entries.size() && start < 0; index++) {
            for (Expression label : entries.get(index).getLabels()) {
                Optional<Object> value = evaluate(label);
                if (value.isEmpty()) {
                    return Optional.empty();
                }
                if (same(value.get(), selector.get())) {
                    start = index;
                }
            }
        }
        if (start < 0) {
            start = indexOfDefault(entries);
        }
        List<SwitchEntry> reached = new ArrayList<>();
        for (int index = Math.max(start, 0); start >= 0 && index < entries.size(); index++) {
            SwitchEntry current = entries.get(index);
            reached.add(current);
            if (current.getType() != SwitchEntry.Type.STATEMENT_GROUP || endsWithExit(current)) {
                break;
            }
        }
        return Optional.of(reached);
    }

    private int indexOfDefault(List<SwitchEntry> entries) {
        for (int index = 0; index < entries.size(); index++) {
            if (entries.get(index).getLabels().isEmpty()) {
                return index;
            }
        }
        return -1;
    }

    private boolean endsWithExit(SwitchEntry entry) {
        if (entry.getStatements().isEmpty()) {
            return false;
        }
        Statement last = entry.getStatements().get(entry.getStatements().size() - 1);
        return last.isBreakStmt() || last.isReturnStmt() || last.isThrowStmt() || last.isContinueStmt()
                || last.isYieldStmt();
    }

    public boolean intWidth(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isIntegerLiteralExpr() || value.isCharLiteralExpr()) {
            return true;
        }
        if (value.isUnaryExpr()) {
            return intWidth(value.asUnaryExpr().getExpression());
        }
        if (value.isBinaryExpr()) {
            BinaryExpr binary = value.asBinaryExpr();
            return intWidth(binary.getLeft())
                    && (ConstantArithmetic.isShift(binary.getOperator()) || intWidth(binary.getRight()));
        }
        return LocalTypes.typeOf(value).filter(type -> switch (type) {
            case "int", "Integer", "byte", "Byte", "short", "Short", "char", "Character" -> true;
            default -> false;
        }).isPresent();
    }

    public boolean isReassigned(Node variable) {
        return Nodes.localBindingScope(variable).map(callable -> changedIn(callable).contains(variable)).orElse(false);
    }

    /**
     * Переменные, которым в методе что-то присваивают или которые меняют через ++ и --. Собираются один раз
     * на метод: иначе ради каждой переменной метод обходится заново
     */
    private Set<Node> changedIn(Node callable) {
        synchronized (callable) {
            if (callable.containsData(CHANGED)) {
                return callable.getData(CHANGED);
            }
            Set<Node> changed = Collections.newSetFromMap(new IdentityHashMap<>());
            callable.findAll(AssignExpr.class).stream()
                    .map(AssignExpr::getTarget)
                    .map(Nodes::unwrap)
                    .filter(Expression::isNameExpr)
                    .forEach(target -> LocalTypes.findDeclaration(target).ifPresent(changed::add));
            callable.findAll(UnaryExpr.class).stream()
                    .filter(unary -> CHANGES.contains(unary.getOperator()))
                    .map(unary -> Nodes.unwrap(unary.getExpression()))
                    .filter(Expression::isNameExpr)
                    .forEach(target -> LocalTypes.findDeclaration(target).ifPresent(changed::add));
            callable.setData(CHANGED, changed);
            return changed;
        }
    }
}
