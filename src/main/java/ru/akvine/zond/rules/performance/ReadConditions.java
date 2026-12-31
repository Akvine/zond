package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Необходимые условия чтения. Неизвестная проверка не доказывает несовместимость путей. */
public record ReadConditions(List<Fact> facts, String guard, boolean possible) {
    public static final ReadConditions ALWAYS = new ReadConditions(List.of(), "", true);
    public static final ReadConditions NEVER = new ReadConditions(List.of(), "", false);
    private static final int MAX_FACTS = 12;

    private static final Set<String> INTEGRAL = Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long");

    public record Fact(String argument, boolean nullTest, boolean expected, ReadInterval interval) {
        public boolean contradicts(Fact other) {
            if (!argument.equals(other.argument)) {
                return false;
            }
            if (interval != null || other.interval != null) {
                return interval != null && other.interval != null && interval.disjoint(other.interval);
            }
            return nullTest == other.nullTest && expected != other.expected;
        }
    }

    public ReadConditions {
        facts = List.copyOf(facts);
    }

    public boolean compatible(ReadConditions other) {
        return possible && other.possible && facts.stream().noneMatch(fact -> other.facts.stream().anyMatch(fact::contradicts));
    }

    /** Путь, на котором условная запись не выполняется. При нескольких фактах не придумываем обратный путь. */
    public ReadConditions withoutWrite() {
        if (!possible) {
            return ALWAYS;
        }
        if (facts.size() != 1) {
            return NEVER;
        }
        Fact fact = facts.getFirst();
        ReadInterval inverted = fact.interval() == null ? null : fact.interval().inverse();
        return new ReadConditions(List.of(new Fact(fact.argument(), fact.nullTest(), !fact.expected(), inverted)),
                guard, true);
    }

    public ReadConditions and(ReadConditions other) {
        if (this == ALWAYS || other == ALWAYS) {
            return this == ALWAYS ? other : this;
        }
        if (!compatible(other)) {
            return NEVER;
        }
        List<Fact> combined = new ArrayList<>(facts);
        for (Fact fact : other.facts) {
            if (combined.size() < MAX_FACTS && !combined.contains(fact)) {
                combined.add(fact);
            }
        }
        String location = guard.isEmpty() ? other.guard : guard;
        return new ReadConditions(combined, location, true);
    }

    /** Если у одного запроса несколько путей, необходимы только общие для всех факты. */
    public ReadConditions alternative(ReadConditions other) {
        if (!possible || !other.possible) {
            return possible ? this : other;
        }
        List<Fact> shared = facts.stream().filter(other.facts::contains).toList();
        return new ReadConditions(shared, guard.equals(other.guard) ? guard : "", true);
    }

    public ReadConditions bind(MethodCallExpr site, Function<Expression, Optional<String>> naming) {
        if (facts.isEmpty()) {
            return this;
        }
        ReadConditions result = new ReadConditions(List.of(), guard, possible);
        for (Fact fact : facts) {
            if (fact.argument().startsWith("#")) {
                int index = Integer.parseInt(fact.argument().substring(1));
                if (index < site.getArguments().size()) {
                    Expression argument = Nodes.unwrap(site.getArgument(index));
                    result = result.and(fact.interval() == null
                            ? require(argument, fact.nullTest(), fact.expected(), naming)
                            : numeric(argument, fact.interval(), naming));
                }
            }
        }
        return result;
    }

    public static ReadConditions at(MethodCallExpr site, Function<Expression, Optional<String>> naming) {
        return atNode(site, naming);
    }

    public static ReadConditions atNode(Node site, Function<Expression, Optional<String>> naming) {
        ReadConditions path = ALWAYS;
        Node child = site;
        Node parent = child.getParentNode().orElse(null);
        while (parent != null && !(parent instanceof MethodDeclaration) && path.possible()) {
            if (parent instanceof IfStmt branch && child != branch.getCondition()) {
                path = path.and(test(branch.getCondition(), child == branch.getThenStmt(), naming));
            } else if (parent instanceof ConditionalExpr choice && child != choice.getCondition()) {
                path = path.and(test(choice.getCondition(), child == choice.getThenExpr(), naming));
            } else if (parent instanceof BinaryExpr binary && child == binary.getRight()
                    && (binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR)) {
                path = path.and(test(binary.getLeft(), binary.getOperator() == BinaryExpr.Operator.AND, naming));
            } else if (parent instanceof BlockStmt block && child instanceof Statement) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == child) {
                        break;
                    }
                    if (earlier instanceof IfStmt branch) {
                        if (terminates(branch.getThenStmt())) {
                            path = path.and(test(branch.getCondition(), false, naming));
                        }
                        if (branch.getElseStmt().filter(ReadConditions::terminates).isPresent()) {
                            path = path.and(test(branch.getCondition(), true, naming));
                        }
                    }
                }
            }
            child = parent;
            parent = parent.getParentNode().orElse(null);
        }
        return path;
    }

    public static boolean terminates(Statement statement) {
        while (statement instanceof BlockStmt block && !block.getStatements().isEmpty()) {
            statement = block.getStatement(block.getStatements().size() - 1);
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    public static ReadConditions test(Expression expression, boolean expected,
                                      Function<Expression, Optional<String>> naming) {
        Expression condition = Nodes.unwrap(expression);
        ReadConditions result = require(condition, false, expected, naming);
        String method = condition.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getNameAsString).orElse("");
        String location = condition.getBegin().map(pos -> method + ":" + pos.line).orElse("");
        return new ReadConditions(result.facts(), location, result.possible());
    }

    public static ReadConditions require(Expression expression, boolean nullTest, boolean expected,
                                         Function<Expression, Optional<String>> naming) {
        Expression value = Nodes.unwrap(expression);
        while (!nullTest && value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            value = Nodes.unwrap(unary.getExpression());
            expected = !expected;
        }
        if (!nullTest && value instanceof BinaryExpr comparison
                && (comparison.getOperator() == BinaryExpr.Operator.EQUALS
                || comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            if (left.isNullLiteralExpr() || right.isNullLiteralExpr()) {
                value = left.isNullLiteralExpr() ? right : left;
                nullTest = true;
                expected = expected == (comparison.getOperator() == BinaryExpr.Operator.EQUALS);
            }
        }
        if (!nullTest && value instanceof BinaryExpr binary) {
            return comparison(binary, expected, naming);
        }
        if (nullTest && (value.isLiteralExpr() || value.isObjectCreationExpr())) {
            return value.isNullLiteralExpr() == expected ? ALWAYS : NEVER;
        }
        if (!nullTest && value.isBooleanLiteralExpr()) {
            return value.asBooleanLiteralExpr().getValue() == expected ? ALWAYS : NEVER;
        }
        Optional<String> key = stableKey(value, naming);
        if (key.isEmpty()) {
            return ALWAYS;
        }
        return new ReadConditions(List.of(new Fact(key.get(), nullTest, expected, null)), "", true);
    }

    public static ReadConditions comparison(BinaryExpr expression, boolean expected,
                                             Function<Expression, Optional<String>> naming) {
        BinaryExpr.Operator operator = expression.getOperator();
        if (operator == BinaryExpr.Operator.AND || operator == BinaryExpr.Operator.OR) {
            ReadConditions left = require(expression.getLeft(), false, expected, naming);
            ReadConditions right = require(expression.getRight(), false, expected, naming);
            return expected == (operator == BinaryExpr.Operator.AND) ? left.and(right) : left.alternative(right);
        }
        Expression variable = Nodes.unwrap(expression.getLeft());
        Optional<Long> constant = ReadInterval.number(expression.getRight());
        boolean reverse = constant.isEmpty();
        if (reverse) {
            variable = Nodes.unwrap(expression.getRight());
            constant = ReadInterval.number(expression.getLeft());
        }
        if (constant.isEmpty()) {
            return ALWAYS;
        }
        ReadInterval interval = ReadInterval.of(operator, reverse, expected, constant.get());
        return interval == null ? ALWAYS : numeric(variable, interval, naming);
    }

    public static ReadConditions numeric(Expression value, ReadInterval interval,
                                         Function<Expression, Optional<String>> naming) {
        if (interval.minimum() > interval.maximum()) {
            return NEVER;
        }
        Optional<Long> number = ReadInterval.number(value);
        if (number.isPresent()) {
            return interval.contains(number.get()) ? ALWAYS : NEVER;
        }
        if (!value.isNameExpr() || LocalTypes.typeOf(value).filter(INTEGRAL::contains).isEmpty()) {
            return ALWAYS;
        }
        return stableKey(value, naming)
                .map(key -> new ReadConditions(List.of(new Fact(key, false, false, interval)), "", true))
                .orElse(ALWAYS);
    }

    public static Optional<String> stableKey(Expression value, Function<Expression, Optional<String>> naming) {
        if (!value.isNameExpr() || LocalTypes.findDeclaration(value)
                .filter(node -> node instanceof Parameter || node instanceof VariableDeclarator variable
                        && !(variable.getParentNode().orElse(null) instanceof FieldDeclaration))
                .filter(node -> !ConstantValues.isReassigned(node)).isEmpty()) {
            return Optional.empty();
        }
        return naming.apply(value).filter(name -> !name.startsWith("="));
    }
}
