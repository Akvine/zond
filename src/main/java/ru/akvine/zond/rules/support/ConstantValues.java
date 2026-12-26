package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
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

    // Через сколько переменных и вложенных выражений прослеживается значение
    private static final int MAX_DEPTH = 8;
    private static final Set<UnaryExpr.Operator> CHANGES = Set.of(UnaryExpr.Operator.PREFIX_INCREMENT,
            UnaryExpr.Operator.PREFIX_DECREMENT, UnaryExpr.Operator.POSTFIX_INCREMENT,
            UnaryExpr.Operator.POSTFIX_DECREMENT);

    /**
     * @return значение выражения, если оно известно без запуска кода
     */
    public Optional<Object> evaluate(Expression expression) {
        return evaluate(expression, 0).map(ConstantArithmetic::result);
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
        Node child = node;
        Node parent = node.getParentNode().orElse(null);
        while (parent != null && child != boundary) {
            if (parent instanceof IfStmt branch && branch.getCondition() != child) {
                Optional<Boolean> known = condition(branch.getCondition());
                if (known.isPresent() && known.get() != (branch.getThenStmt() == child)) {
                    return true;
                }
            }
            if (parent instanceof ConditionalExpr branch && branch.getCondition() != child) {
                Optional<Boolean> known = condition(branch.getCondition());
                if (known.isPresent() && known.get() != (branch.getThenExpr() == child)) {
                    return true;
                }
            }
            if (parent instanceof BinaryExpr binary && binary.getRight() == child
                    && shortCircuited(binary)) {
                return true;
            }
            if (parent instanceof WhileStmt loop && loop.getBody() == child
                    && condition(loop.getCondition()).filter(Boolean.FALSE::equals).isPresent()) {
                return true;
            }
            if (parent instanceof ForStmt loop && (loop.getBody() == child || containsUpdate(loop, child))
                    && loop.getCompare().flatMap(ConstantValues::condition).filter(Boolean.FALSE::equals).isPresent()) {
                return true;
            }
            if (parent instanceof SwitchEntry entry && entry.getParentNode().orElse(null) instanceof SwitchNode choice
                    && containsStatement(entry, child) && isSkipped(choice, entry)) {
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

    private boolean shortCircuited(BinaryExpr binary) {
        return switch (binary.getOperator()) {
            case AND -> condition(binary.getLeft()).filter(Boolean.FALSE::equals).isPresent();
            case OR -> condition(binary.getLeft()).filter(Boolean.TRUE::equals).isPresent();
            default -> false;
        };
    }

    private boolean containsUpdate(ForStmt loop, Node child) {
        return loop.getUpdate().stream().anyMatch(update -> update == child);
    }

    private boolean containsStatement(SwitchEntry entry, Node child) {
        return entry.getStatements().stream().anyMatch(statement -> statement == child);
    }

    private boolean isSkipped(SwitchNode choice, SwitchEntry entry) {
        return liveEntries(choice).filter(reached -> reached.stream().noneMatch(found -> found == entry)).isPresent();
    }

    /**
     * switch (selector) с известным значением: case, с которого начнется выполнение, и те, куда оно провалится.
     *
     * @return пусто, если значение или метки неизвестны (case RED у enum) и выполниться может любая ветка
     */
    public Optional<List<SwitchEntry>> liveEntries(SwitchNode choice) {
        Optional<Object> selector = evaluate(choice.getSelector());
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

    private Optional<Object> evaluate(Expression expression, int depth) {
        if (depth > MAX_DEPTH) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(expression);
        try {
            if (value.isIntegerLiteralExpr()) {
                return Optional.of(value.asIntegerLiteralExpr().asNumber().intValue());
            }
            if (value.isLongLiteralExpr()) {
                return Optional.of(value.asLongLiteralExpr().asNumber().longValue());
            }
            if (value.isDoubleLiteralExpr()) {
                String literal = value.asDoubleLiteralExpr().getValue();
                if (literal.endsWith("f") || literal.endsWith("F")) {
                    return Optional.of(Float.parseFloat(literal.replace("_", "")));
                }
                return Optional.of(value.asDoubleLiteralExpr().asDouble());
            }
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
        if (value.isCharLiteralExpr()) {
            return Optional.of(value.asCharLiteralExpr().asChar());
        }
        if (value.isCastExpr() && value.asCastExpr().getType().isPrimitiveType()) {
            String type = value.asCastExpr().getType().asPrimitiveType().getType().asString();
            return evaluate(value.asCastExpr().getExpression(), depth + 1)
                    .filter(known -> known instanceof Boolean && type.equals("boolean")
                            || ConstantArithmetic.numeric(known) && !type.equals("boolean"))
                    .map(known -> ConstantArithmetic.convert(type, known));
        }
        if (value.isBooleanLiteralExpr()) {
            return Optional.of(value.asBooleanLiteralExpr().getValue());
        }
        if (value.isStringLiteralExpr()) {
            return Optional.of(value.asStringLiteralExpr().asString());
        }
        if (value.isUnaryExpr()) {
            return unary(value.asUnaryExpr(), depth);
        }
        if (value.isBinaryExpr()) {
            return binary(value.asBinaryExpr(), depth);
        }
        if (value.isConditionalExpr()) {
            ConditionalExpr branch = value.asConditionalExpr();
            return evaluate(branch.getCondition(), depth + 1)
                    .filter(Boolean.class::isInstance)
                    .flatMap(known -> selectedValue(branch, (Boolean) known, depth));
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            return variable(value, depth);
        }
        if (value.isMethodCallExpr()) {
            return stringMethod(value.asMethodCallExpr(), depth);
        }
        return Optional.empty();
    }

    private Optional<Object> selectedValue(ConditionalExpr branch, boolean thenSelected, int depth) {
        Expression selected = thenSelected ? branch.getThenExpr() : branch.getElseExpr();
        Expression other = thenSelected ? branch.getElseExpr() : branch.getThenExpr();
        Optional<Object> known = evaluate(selected, depth + 1);
        if (known.isEmpty() || !ConstantArithmetic.numeric(known.get())) {
            return known;
        }
        // Условное выражение может расширять результат даже при известном условии.
        Optional<String> type = NumericTypes.promoted(selected, other);
        if (type.isEmpty()) {
            return known;
        }
        if (type.get().equals("int") && charResult(selected, other, depth)) {
            return known.map(value -> ConstantArithmetic.convert("char", value));
        }
        return known.map(value -> ConstantArithmetic.convert(type.get(), value));
    }

    // В паре char и int типом всего выражения остаётся char, только если int —
    // константа времени компиляции и представима без потерь.
    private boolean charResult(Expression selected, Expression other, int depth) {
        String first = LocalTypes.typeOf(selected).orElse("");
        String second = LocalTypes.typeOf(other).orElse("");
        if (first.equals("char") && second.equals("char")) {
            return true;
        }
        Expression integer;
        if (first.equals("char") && second.equals("int")) {
            integer = other;
        } else if (first.equals("int") && second.equals("char")) {
            integer = selected;
        } else {
            return false;
        }
        if (!Nodes.unwrap(integer).isIntegerLiteralExpr()) {
            return false;
        }
        return evaluate(integer, depth + 1).filter(value -> value instanceof Integer n
                && n >= Character.MIN_VALUE && n <= Character.MAX_VALUE).isPresent();
    }

    private Optional<Object> unary(UnaryExpr unary, int depth) {
        Optional<Object> operand = evaluate(unary.getExpression(), depth + 1);
        if (unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return operand.filter(Boolean.class::isInstance).map(value -> !(Boolean) value);
        }
        return operand.flatMap(value -> ConstantArithmetic.unary(unary.getOperator(), value));
    }

    private Optional<Object> binary(BinaryExpr binary, int depth) {
        Optional<Object> left = evaluate(binary.getLeft(), depth + 1);
        // false && x и true || x известны и без правой части
        if (binary.getOperator() == BinaryExpr.Operator.AND && left.filter(Boolean.FALSE::equals).isPresent()
                || binary.getOperator() == BinaryExpr.Operator.OR && left.filter(Boolean.TRUE::equals).isPresent()) {
            return left;
        }
        Optional<Object> right = evaluate(binary.getRight(), depth + 1);
        if (left.isEmpty() || right.isEmpty()) {
            return Optional.empty();
        }
        Object a = left.get();
        Object b = right.get();
        if (binary.getOperator() == BinaryExpr.Operator.PLUS && (a instanceof String || b instanceof String)) {
            return Optional.of(String.valueOf(a) + b);
        }
        if ((binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                && referenceOperand(binary.getLeft()) && referenceOperand(binary.getRight())) {
            // Для двух ссылок == проверяет идентичность объектов, в том числе у классов-обёрток.
            return Optional.empty();
        }
        if (a instanceof Boolean first && b instanceof Boolean second) {
            return switch (binary.getOperator()) {
                case AND, BINARY_AND -> Optional.of(first && second);
                case OR, BINARY_OR -> Optional.of(first || second);
                case XOR -> Optional.of(first ^ second);
                case EQUALS -> Optional.of(first.equals(second));
                case NOT_EQUALS -> Optional.of(!first.equals(second));
                default -> Optional.empty();
            };
        }
        return ConstantArithmetic.binary(binary.getOperator(), a, b);
    }

    private boolean referenceOperand(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            return ConstantDeclarations.variable(value).map(variable -> !variable.getType().isPrimitiveType())
                    .orElseGet(() -> value.isNameExpr() || JdkConstants.read(value.asFieldAccessExpr()).isEmpty());
        }
        if (value.isConditionalExpr()) {
            return LocalTypes.typeOf(value).map(type -> !isPrimitive(type)).orElse(true);
        }
        return value.isStringLiteralExpr();
    }

    private boolean isPrimitive(String type) {
        return switch (type) {
            case "boolean", "byte", "short", "int", "long", "char", "float", "double" -> true;
            default -> false;
        };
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

    private Optional<Object> variable(Expression name, int depth) {
        VariableDeclarator variable = ConstantDeclarations.variable(name).orElse(null);
        if (variable == null) {
            return name.isFieldAccessExpr() ? JdkConstants.read(name.asFieldAccessExpr()) : Optional.empty();
        }
        if (variable.getInitializer().isEmpty() || !ConstantDeclarations.stable(variable)) {
            return Optional.empty();
        }
        Optional<Object> initial = evaluate(variable.getInitializer().get(), depth + 1);
        if (variable.getType().isPrimitiveType()) {
            String type = variable.getType().asPrimitiveType().getType().asString();
            return initial.map(value -> ConstantArithmetic.convert(type, value));
        }
        return initial;
    }

    public boolean isReassigned(Node variable) {
        return Nodes.enclosingCallable(variable).map(callable -> changedIn(callable).contains(variable)).orElse(false);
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

    // "ABC".charAt(1), guess.length(), mode.equals("safe")
    private Optional<Object> stringMethod(MethodCallExpr call, int depth) {
        Optional<Object> scope = call.getScope().flatMap(found -> evaluate(found, depth + 1));
        if (scope.isEmpty() || !(scope.get() instanceof String text)) {
            return Optional.empty();
        }
        List<Optional<Object>> arguments = call.getArguments().stream()
                .map(argument -> evaluate(argument, depth + 1))
                .toList();
        if (arguments.stream().anyMatch(Optional::isEmpty)) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (arguments.isEmpty()) {
            return switch (method) {
                case "length" -> Optional.of(text.length());
                case "isBlank" -> Optional.of(text.isBlank());
                case "isEmpty" -> Optional.of(text.isEmpty());
                default -> Optional.empty();
            };
        }
        Object argument = arguments.get(0).get();
        if (arguments.size() == 1 && "charAt".equals(method) && argument instanceof Integer index
                && index >= 0 && index < text.length()) {
            return Optional.of(text.charAt(index));
        }
        if (arguments.size() == 1 && "equals".equals(method)) {
            return Optional.of(text.equals(argument));
        }
        return Optional.empty();
    }
}
