package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithStatements;
import com.github.javaparser.ast.stmt.AssertStmt;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import lombok.experimental.UtilityClass;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Защищено ли использование значения проверкой, которая стоит на пути выполнения к нему.
 * <p>
 * Проверка где-нибудь в методе защитой не считается: она должна либо охватывать использование
 * (условие if, цикла, тернарного оператора, левая часть && и ||), либо стоять выше и обрывать выполнение
 * (if (list.isEmpty()) return;). Для проверки с учетом направления ветки служит isProven.
 */
@UtilityClass
public class Guards {
    private static final String FAIL = "fail";
    private static final Set<String> TRUE_ASSERTIONS = Set.of(
            "isTrue", "state", "checkArgument", "checkState", "assertTrue", "verify");
    // Assert, Asserts, Assertions, Preconditions, Validate, Objects, Verify, Checks, Guard
    private static final Pattern ASSERTION_OWNER =
            Pattern.compile("(?i).*(assert|precondition|validate|objects|verify|checks?|guard|ensure|require)\\w*");
    // Свой или статически импортированный помощник: checkArgument(...), requireNonNull(...), assertValid(...)
    private static final Pattern ASSERTION_NAME = Pattern.compile("(assert|check|require|ensure|verify)\\w*");
    // throwNotFound(...), rethrow(...); throwIfEmpty(...) бросает не всегда
    private static final Pattern THROWING_NAME = Pattern.compile("(re)?throw(?!If|When|Unless|On)\\w*");
    private static final Pattern FAILING_OWNER =
            Pattern.compile("(?i).*(assert|exception|error|fail|precondition|validat|check|throw).*");
    // Objects.nonNull(x), Objects.requireNonNull(x), StringUtils.hasText(x), Assert.notNull(x, ...)
    private static final Set<String> NULL_CHECK_METHODS = Set.of(
            "nonNull", "isNull", "requireNonNull", "notNull", "hasText", "hasLength", "isEmpty", "isNotEmpty",
            "isBlank", "isNotBlank", "ofNullable");

    /**
     * @param usage   место, где значение используется без права на ошибку: list.get(0), optional.get()
     * @param isCheck распознает проверку этого значения: list.isEmpty(), optional.isPresent()
     */
    public boolean isGuarded(Node usage, Predicate<Expression> isCheck) {
        Node child = usage;
        Node parent = usage.getParentNode().orElse(null);
        Node boundary = Nodes.enclosingCallable(usage).orElse(null);
        while (parent != null && child != boundary) {
            if (isGuardedBy(parent, child, isCheck)) {
                return true;
            }
            child = parent;
            parent = parent.getParentNode().orElse(null);
        }
        return false;
    }

    /**
     * @param proves проверка и ее результат на пути к использованию, например isEmpty() == false
     * @param assertion вызов, который сам бросает исключение, если значение не подходит
     */
    public boolean isProven(Node usage, BiPredicate<Expression, Boolean> proves, Predicate<MethodCallExpr> assertion) {
        return provenOnPath(usage, proves, assertion, true);
    }

    /** Проверяет только условия переходов. Java assert может быть отключён при запуске. */
    public boolean guardedByBranch(Node usage, BiPredicate<Expression, Boolean> proves) {
        return provenOnPath(usage, proves, call -> false, false);
    }

    private boolean provenOnPath(Node usage, BiPredicate<Expression, Boolean> proves,
                                 Predicate<MethodCallExpr> assertion, boolean allowAssertions) {
        Node boundary = Nodes.enclosingCallable(usage).orElse(null);
        for (Node child = usage; child != boundary; ) {
            Node parent = child.getParentNode().orElse(null);
            if (parent == null) {
                break;
            }
            if (provenOnBranch(parent, child, proves)
                    || parent instanceof NodeWithStatements<?> block
                    && provenBefore(block.getStatements(), child, proves, assertion, allowAssertions)) {
                return true;
            }
            child = parent;
        }
        return false;
    }

    private boolean provenOnBranch(Node parent, Node child, BiPredicate<Expression, Boolean> proves) {
        if (parent instanceof IfStmt branch) {
            return child != branch.getCondition() && implies(branch.getCondition(), child == branch.getThenStmt(), proves);
        }
        if (parent instanceof ConditionalExpr ternary) {
            return child != ternary.getCondition() && implies(ternary.getCondition(), child == ternary.getThenExpr(), proves);
        }
        if (parent instanceof BinaryExpr binary && child == binary.getRight() && isShortCircuit(binary)) {
            return implies(binary.getLeft(), binary.getOperator() == BinaryExpr.Operator.AND, proves);
        }
        if (parent instanceof WhileStmt loop) {
            return child == loop.getBody() && implies(loop.getCondition(), true, proves);
        }
        // Условие for защищает и тело, и обновление, но не инициализацию.
        return parent instanceof ForStmt loop && (child == loop.getBody() || loop.getUpdate().stream().anyMatch(e -> e == child))
                && loop.getCompare().filter(test -> implies(test, true, proves)).isPresent();
    }

    private boolean provenBefore(List<Statement> statements, Node child, BiPredicate<Expression, Boolean> proves,
                                 Predicate<MethodCallExpr> assertion, boolean allowAssertions) {
        for (Statement statement : statements) {
            if (statement == child) {
                break;
            }
            if (statement instanceof IfStmt branch && provenAfter(branch, proves)) {
                return true;
            }
            if (!allowAssertions) {
                continue;
            }
            if (statement instanceof AssertStmt check && implies(check.getCheck(), true, proves)) {
                return true;
            }
            if (statement.isExpressionStmt()
                    && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                    && (assertion.test(call) || TRUE_ASSERTIONS.contains(call.getNameAsString())
                    && !call.getArguments().isEmpty() && implies(call.getArgument(0), true, proves))) {
                return true;
            }
        }
        return false;
    }

    // Каждая ветка, которая доходит до следующего оператора, должна гарантировать свойство.
    private boolean provenAfter(IfStmt branch, BiPredicate<Expression, Boolean> proves) {
        boolean thenSafe = alwaysExits(branch.getThenStmt()) || implies(branch.getCondition(), true, proves);
        return thenSafe && (implies(branch.getCondition(), false, proves)
                || branch.getElseStmt().filter(other -> alwaysExits(other)
                        || other instanceof IfStmt nested && provenAfter(nested, proves)).isPresent());
    }

    public boolean implies(Expression condition, boolean truth, BiPredicate<Expression, Boolean> proves) {
        return implies(condition, truth, proves, true);
    }

    private boolean implies(Expression condition, boolean truth, BiPredicate<Expression, Boolean> proves,
                            boolean followFlag) {
        Expression value = Nodes.unwrap(condition);
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return implies(unary.getExpression(), !truth, proves, followFlag);
        }
        if (value instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean equal = truth == (binary.getOperator() == BinaryExpr.Operator.EQUALS);
            if (binary.getRight().isBooleanLiteralExpr()) {
                boolean flag = binary.getRight().asBooleanLiteralExpr().getValue();
                return implies(binary.getLeft(), flag == equal, proves, followFlag);
            }
            if (binary.getLeft().isBooleanLiteralExpr()) {
                boolean flag = binary.getLeft().asBooleanLiteralExpr().getValue();
                return implies(binary.getRight(), flag == equal, proves, followFlag);
            }
        }
        if (value instanceof BinaryExpr binary && isShortCircuit(binary)) {
            // При истинном && и ложном || известны обе части. Иначе свойство нужно на обоих путях.
            boolean bothKnown = truth == (binary.getOperator() == BinaryExpr.Operator.AND);
            boolean left = implies(binary.getLeft(), truth, proves, followFlag);
            if (bothKnown) {
                return left || implies(binary.getRight(), truth, proves, followFlag);
            }
            return left && implies(binary.getRight(), truth, proves, followFlag);
        }
        if (followFlag && value.isNameExpr()) {
            if (proves.test(value, truth)) {
                return true;
            }
            return LocalTypes.findDeclaration(value)
                    .filter(declared -> declared instanceof VariableDeclarator
                            && !ConstantValues.isReassigned(declared))
                    .flatMap(declared -> ((VariableDeclarator) declared).getInitializer())
                    .filter(init -> implies(init, truth, proves, false)).isPresent();
        }
        return proves.test(value, truth);
    }

    /**
     * @return true, если выражение проверяет переменную на null: x == null, x != null, Objects.nonNull(x),
     * StringUtils.hasText(x) и подобные
     */
    public boolean isNullCheck(Expression expression, String variable) {
        if (expression.isBinaryExpr()) {
            BinaryExpr comparison = expression.asBinaryExpr();
            boolean isEquality = comparison.getOperator() == BinaryExpr.Operator.EQUALS
                    || comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
            return isEquality && (isVariableAndNull(comparison.getLeft(), comparison.getRight(), variable)
                    || isVariableAndNull(comparison.getRight(), comparison.getLeft(), variable));
        }
        return expression.isMethodCallExpr()
                && NULL_CHECK_METHODS.contains(expression.asMethodCallExpr().getNameAsString())
                && expression.asMethodCallExpr().getArguments().stream()
                .anyMatch(argument -> argument.toString().equals(variable));
    }

    private boolean isVariableAndNull(Expression first, Expression second, String variable) {
        return first.toString().equals(variable) && second.isNullLiteralExpr();
    }

    // child - часть parent, через которую мы поднялись от использования
    private boolean isGuardedBy(Node parent, Node child, Predicate<Expression> isCheck) {
        if (parent instanceof IfStmt branch) {
            return child != branch.getCondition() && hasCheck(branch.getCondition(), isCheck);
        }
        if (parent instanceof ConditionalExpr ternary) {
            return child != ternary.getCondition() && hasCheck(ternary.getCondition(), isCheck);
        }
        // list.isEmpty() || list.get(0) == null: правая часть вычисляется только после левой
        if (parent instanceof BinaryExpr binary && isShortCircuit(binary)) {
            return child == binary.getRight() && hasCheck(binary.getLeft(), isCheck);
        }
        if (parent instanceof WhileStmt loop) {
            return child != loop.getCondition() && hasCheck(loop.getCondition(), isCheck);
        }
        if (parent instanceof ForStmt loop) {
            return loop.getCompare().filter(compare -> child != compare && hasCheck(compare, isCheck)).isPresent();
        }
        // switch (list.size()) { case 1 -> list.get(0); }
        if (parent instanceof SwitchEntry entry) {
            return entry.getParentNode().filter(owner -> hasCheck(selector(owner), isCheck)).isPresent()
                    || exitsBefore(entry.getStatements(), child, isCheck);
        }
        if (parent instanceof BlockStmt block) {
            return exitsBefore(block.getStatements(), child, isCheck);
        }
        // stream.filter(list -> !list.isEmpty()).map(list -> list.get(0)): проверка - в операции выше по цепочке
        if (parent instanceof LambdaExpr lambda) {
            return isCheckedEarlierInChain(lambda, isCheck);
        }
        return false;
    }

    // Выше по блоку стоит проверка, после которой выполнение дальше не идет: if (list.isEmpty()) return;
    private boolean exitsBefore(List<Statement> statements, Node child, Predicate<Expression> isCheck) {
        for (Statement statement : statements) {
            if (statement == child) {
                return false;
            }
            if (statement instanceof AssertStmt assertion && hasCheck(assertion.getCheck(), isCheck)) {
                return true;
            }
            if (isAssertionCall(statement, isCheck)) {
                return true;
            }
            if (statement instanceof IfStmt branch
                    && hasCheck(branch.getCondition(), isCheck)
                    && (alwaysExits(branch.getThenStmt()) || branch.getElseStmt().filter(Guards::alwaysExits).isPresent())) {
                return true;
            }
        }
        return false;
    }

    // Assert.state(child instanceof Map, ...), Preconditions.checkArgument(!list.isEmpty()), Asserts.isNotNull(user):
    // проверка записана вызовом помощника, который бросает исключение, когда условие не выполнено
    private boolean isAssertionCall(Statement statement, Predicate<Expression> isCheck) {
        if (!statement.isExpressionStmt() || !statement.asExpressionStmt().getExpression().isMethodCallExpr()) {
            return false;
        }
        MethodCallExpr call = statement.asExpressionStmt().getExpression().asMethodCallExpr();
        boolean assertion = call.getScope()
                .map(scope -> ASSERTION_OWNER.matcher(scope.toString()).matches())
                .orElseGet(() -> ASSERTION_NAME.matcher(call.getNameAsString()).matches());
        return assertion && (isCheck.test(call)
                || call.getArguments().stream().anyMatch(argument -> hasCheck(argument, isCheck)));
    }

    public static boolean alwaysExits(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return !block.getStatements().isEmpty() && alwaysExits(block.getStatements().getLast().get());
        }
        return statement instanceof ReturnStmt
                || statement instanceof ThrowStmt
                || statement instanceof ContinueStmt
                || statement instanceof BreakStmt
                || isFailingCall(statement);
    }

    // Asserts.fail("нет такого пользователя"), throwNotFound(id), ExceptionUtils.rethrow(e): метод, который
    // сам всегда бросает исключение, - тот же выход из ветки, что и throw
    private boolean isFailingCall(Statement statement) {
        if (!statement.isExpressionStmt() || !statement.asExpressionStmt().getExpression().isMethodCallExpr()) {
            return false;
        }
        MethodCallExpr call = statement.asExpressionStmt().getExpression().asMethodCallExpr();
        String name = call.getNameAsString();
        if (THROWING_NAME.matcher(name).matches()) {
            return true;
        }
        // promise.fail(error) во Vert.x ничего не бросает: fail считаем выходом только у помощников проверок
        return FAIL.equals(name) && call.getScope()
                .map(scope -> FAILING_OWNER.matcher(scope.toString()).matches())
                .orElse(true);
    }

    private boolean isCheckedEarlierInChain(LambdaExpr lambda, Predicate<Expression> isCheck) {
        Optional<Expression> earlier = lambda.getParentNode()
                .filter(operation -> operation instanceof MethodCallExpr)
                .flatMap(operation -> ((MethodCallExpr) operation).getScope());
        while (earlier.isPresent() && earlier.get().isMethodCallExpr()) {
            MethodCallExpr operation = earlier.get().asMethodCallExpr();
            if (operation.getArguments().stream().anyMatch(argument -> hasCheck(argument, isCheck))) {
                return true;
            }
            earlier = operation.getScope();
        }
        return false;
    }

    private Expression selector(Node switchNode) {
        if (switchNode instanceof SwitchStmt statement) {
            return statement.getSelector();
        }
        return switchNode instanceof SwitchExpr expression ? expression.getSelector() : null;
    }

    // Проверка стоит прямо в условии либо сохранена в переменную: boolean empty = list.isEmpty(); if (empty) ...
    private boolean hasCheck(Expression condition, Predicate<Expression> isCheck) {
        if (condition == null) {
            return false;
        }
        for (Expression part : condition.findAll(Expression.class)) {
            if (isCheck.test(part)) {
                return true;
            }
            boolean isCheckedVariable = part.isNameExpr() && LocalTypes.findInitializer(part)
                    .filter(initializer -> initializer.findAll(Expression.class).stream().anyMatch(isCheck))
                    .isPresent();
            if (isCheckedVariable) {
                return true;
            }
        }
        return false;
    }

    private boolean isShortCircuit(BinaryExpr binary) {
        return binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR;
    }
}
