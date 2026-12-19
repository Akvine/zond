package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.support.QueryFragments.EMPTY;
import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/** Восстанавливает варианты строки в точке использования без исполнения кода приложения. */
public final class QueryVariants {
    private static final DataKey<List<String>> RESOLVED = new DataKey<>() {};
    private static final int MAX_STEPS = 768;
    private static final int MAX_DEPTH = 48;
    private static final int MAX_RETAINED = 16_384;
    private static final Set<String> BUILDERS = Set.of("StringBuilder", "StringBuffer", "StringJoiner");

    private final Map<Node, Long> conditions = new IdentityHashMap<>();
    private final Map<Node, Long> nullTests = new IdentityHashMap<>();
    private final Map<Node, QueryFragments> bindings = new IdentityHashMap<>();
    private final Map<Node, Expression> arguments = new IdentityHashMap<>();
    private final Map<Node, Boolean> active = new IdentityHashMap<>();
    private final QueryLocalFlow locals = new QueryLocalFlow(this);
    private final QueryStringCalls strings = new QueryStringCalls(this);
    private final Function<Expression, QueryFragments> unresolved;
    private int steps;
    private int depth;

    public QueryVariants() {
        this(expression -> UNKNOWN);
    }

    /** Подстановки действуют только в данном обходе и не попадают в кэш статических запросов. */
    public QueryVariants(Function<Expression, QueryFragments> unresolved) {
        this.unresolved = unresolved;
    }

    public static List<String> resolve(Expression use) {
        if (use.isStringLiteralExpr() || use.isTextBlockLiteralExpr()) {
            return StringLiterals.textOf(use).stream().toList();
        }
        synchronized (use) {
            if (use.containsData(RESOLVED)) {
                return use.getData(RESOLVED);
            }
        }
        List<String> result = new QueryVariants().atUse(use);
        if (result.stream().mapToInt(String::length).sum() <= MAX_RETAINED) {
            synchronized (use) {
                use.setData(RESOLVED, result);
            }
        }
        return result;
    }

    public List<String> atUse(Expression use) {
        return alternatives(use).texts();
    }

    public QueryFragments alternatives(Expression use) {
        return restrict(evaluate(use), use);
    }

    public boolean feasible(QueryFragments.Variant variant, Node location) {
        QueryFragments selected = restrict(new QueryFragments(List.of(variant), true), location);
        return !selected.complete() || !selected.variants().isEmpty();
    }

    public QueryFragments restrict(QueryFragments value, Node use) {
        Node child = use;
        Node parent = child.getParentNode().orElse(null);
        while (parent != null && !(parent instanceof MethodDeclaration)) {
            if (parent instanceof IfStmt branch && child != branch.getCondition()) {
                value = guard(value, branch.getCondition(), child == branch.getThenStmt());
            }
            if (parent instanceof BlockStmt block && child instanceof Statement) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == child) {
                        break;
                    }
                    if (earlier instanceof IfStmt branch) {
                        if (terminates(branch.getThenStmt())) {
                            value = guard(value, branch.getCondition(), false);
                        }
                        if (branch.getElseStmt().filter(QueryVariants::terminates).isPresent()) {
                            value = guard(value, branch.getCondition(), true);
                        }
                    }
                }
            }
            child = parent;
            parent = child.getParentNode().orElse(null);
        }
        return value;
    }

    public static boolean terminates(Statement statement) {
        while (statement instanceof BlockStmt block && !block.getStatements().isEmpty()) {
            statement = block.getStatement(block.getStatements().size() - 1);
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    public boolean step() {
        return ++steps <= MAX_STEPS;
    }

    public QueryFragments evaluate(Expression expression) {
        if (!step() || depth >= MAX_DEPTH) {
            return UNKNOWN;
        }
        depth++;
        try {
            Expression unwrapped = Nodes.unwrap(expression);
            QueryFragments result = value(unwrapped);
            return result.complete() ? result : unresolved.apply(unwrapped);
        } finally {
            depth--;
        }
    }

    public QueryFragments value(Expression value) {
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            return StringLiterals.textOf(value).map(QueryFragments::text).orElse(UNKNOWN);
        }
        if (value.isCharLiteralExpr()) {
            return QueryFragments.text(String.valueOf(value.asCharLiteralExpr().asChar()));
        }
        if (value.isIntegerLiteralExpr() || value.isLongLiteralExpr() || value.isBooleanLiteralExpr()) {
            return ConstantValues.evaluate(value).map(String::valueOf).map(QueryFragments::text).orElse(UNKNOWN);
        }
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            if (!binary.getLeft().isBinaryExpr() && !binary.getLeft().isStringLiteralExpr()
                    && !binary.getRight().isStringLiteralExpr()) {
                Optional<Object> sum = ConstantValues.evaluate(binary);
                if (sum.isPresent() && sum.get() instanceof Number number) {
                    return QueryFragments.text(number.toString());
                }
            }
            QueryFragments left = evaluate(binary.getLeft());
            if (!left.complete()) {
                return UNKNOWN;
            }
            return left.append(evaluate(binary.getRight()));
        }
        if (value instanceof ConditionalExpr choice) {
            return choose(choice.getCondition(), choice.getThenExpr(), choice.getElseExpr());
        }
        if (value instanceof SwitchExpr choice) {
            return switchValues(choice);
        }
        if (value instanceof NameExpr || value.isFieldAccessExpr()) {
            return variable(value);
        }
        if (value instanceof ObjectCreationExpr creation && BUILDERS.contains(creation.getType().getNameAsString())) {
            if ("StringJoiner".equals(creation.getType().getNameAsString())) {
                return creation.getArguments().size() == 1 || creation.getArguments().size() == 3 ? EMPTY : UNKNOWN;
            }
            if (creation.getArguments().isEmpty()) {
                return EMPTY;
            }
            Expression initial = creation.getArgument(0);
            return initial.isIntegerLiteralExpr() ? EMPTY : evaluate(initial);
        }
        if (value instanceof MethodCallExpr call) {
            return strings.call(call);
        }
        return UNKNOWN;
    }

    public QueryFragments choose(Expression condition, Expression yes, Expression no) {
        Optional<Boolean> known = ConstantValues.condition(condition);
        if (known.isPresent()) {
            return evaluate(known.get() ? yes : no);
        }
        return guard(evaluate(yes), condition, true).union(guard(evaluate(no), condition, false));
    }

    public QueryFragments switchValues(SwitchExpr choice) {
        QueryFragments result = UNREACHABLE;
        Optional<Object> selector = ConstantValues.evaluate(choice.getSelector());
        for (SwitchEntry entry : choice.getEntries()) {
            if (entry.getType() != SwitchEntry.Type.EXPRESSION || entry.getStatements().size() != 1
                    || !(entry.getStatement(0) instanceof ExpressionStmt statement)) {
                return UNKNOWN;
            }
            if (selector.isPresent() && !entry.getLabels().isEmpty()) {
                boolean known = true;
                for (Expression label : entry.getLabels()) {
                    Optional<Object> value = ConstantValues.evaluate(label);
                    if (value.isPresent() && ConstantValues.same(value.get(), selector.get())) {
                        return evaluate(statement.getExpression());
                    }
                    known &= value.isPresent();
                }
                if (known) {
                    continue;
                }
            }
            result = result.union(evaluate(statement.getExpression()));
        }
        return result;
    }

    public QueryFragments guard(QueryFragments value, Expression condition, boolean expected) {
        Expression test = Nodes.unwrap(condition);
        while (test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            test = Nodes.unwrap(unary.getExpression());
            expected = !expected;
        }
        Optional<Boolean> known = ConstantValues.condition(test);
        if (known.isPresent()) {
            return known.get() == expected ? value : UNREACHABLE;
        }
        Optional<QueryFragments> emptyPaths = strings.emptiness(test, expected);
        if (emptyPaths.isPresent()) {
            return emptyPaths.get().append(value);
        }
        Map<Node, Long> tests = conditions;
        if (test instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            Expression compared = binary.getLeft().isNullLiteralExpr() ? binary.getRight() : binary.getLeft();
            if ((binary.getLeft().isNullLiteralExpr() || binary.getRight().isNullLiteralExpr())
                    && compared.isNameExpr()) {
                tests = nullTests;
                expected = expected == (binary.getOperator() == BinaryExpr.Operator.EQUALS);
                test = compared;
            }
        }
        Node key = test;
        if (test instanceof NameExpr) {
            Optional<Node> declaration = LocalTypes.findDeclaration(test);
            if (declaration.isPresent() && !ConstantValues.isReassigned(declaration.get())) {
                key = declaration.get();
                Expression actual = arguments.get(key);
                if (actual != null && tests == conditions) {
                    arguments.remove(key);
                    try {
                        return guard(value, actual, expected);
                    } finally {
                        arguments.put(key, actual);
                    }
                }
                if (actual != null && tests == nullTests) {
                    Expression argument = Nodes.unwrap(actual);
                    if (argument.isNullLiteralExpr() || argument.isStringLiteralExpr()) {
                        return argument.isNullLiteralExpr() == expected ? value : UNREACHABLE;
                    }
                    key = LocalTypes.findDeclaration(argument).filter(node -> !ConstantValues.isReassigned(node))
                            .orElse(argument);
                }
                QueryFragments parameter = bindings.get(key);
                if (tests == conditions && parameter != null && parameter.texts().size() == 1) {
                    String flag = parameter.texts().getFirst();
                    if (flag.equals("true") || flag.equals("false")) {
                        return Boolean.parseBoolean(flag) == expected ? value : UNREACHABLE;
                    }
                }
            }
        }
        int count = conditions.size() + nullTests.size();
        if (count >= Long.SIZE && !tests.containsKey(key)) {
            return UNKNOWN;
        }
        long bit = tests.computeIfAbsent(key, ignored -> 1L << count);
        return value.under(bit, expected);
    }

    public QueryFragments variable(Expression use) {
        Node declaration = LocalTypes.findDeclaration(use).orElse(null);
        if (declaration != null && bindings.containsKey(declaration)) {
            return bindings.get(declaration);
        }
        VariableDeclarator variable = declaration instanceof VariableDeclarator local
                ? local : QueryConstants.variable(use).orElse(null);
        if (variable == null || active.put(variable, true) != null) {
            return UNKNOWN;
        }
        try {
            boolean mutable = isBuilder(variable);
            QueryFragments initial = variable.getInitializer().map(this::evaluate).orElse(UNKNOWN);
            if (variable.getParentNode().filter(parent -> parent instanceof FieldDeclaration)
                    .isPresent()) {
                return !mutable && QueryConstants.stable(variable) ? initial : UNKNOWN;
            }
            if (!mutable && !ConstantValues.isReassigned(variable)) {
                return initial;
            }
            return locals.atUse(variable, use, initial, mutable);
        } finally {
            active.remove(variable);
        }
    }

    public static boolean isBuilder(VariableDeclarator variable) {
        return BUILDERS.contains(LocalTypes.typeName(variable.getType()))
                || variable.getInitializer().filter(Expression::isObjectCreationExpr)
                .map(init -> init.asObjectCreationExpr().getType().getNameAsString()).filter(BUILDERS::contains).isPresent();
    }

    public QueryFragments assigned(Node variable, QueryFragments current, Expression expression) {
        QueryFragments previous = bindings.put(variable, current);
        try {
            return evaluate(expression);
        } finally {
            if (previous == null) {
                bindings.remove(variable);
            } else {
                bindings.put(variable, previous);
            }
        }
    }

    public QueryFragments helper(MethodCallExpr call) {
        TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
        boolean qualified = call.getScope().isPresent() && !call.getScope().get().isThisExpr();
        if (qualified) {
            Expression scope = call.getScope().get();
            if (!(scope instanceof NameExpr type) || LocalTypes.findDeclaration(type).isPresent()) {
                return UNKNOWN;
            }
            owner = ProjectDeclarations.of(call).find(type.getNameAsString(), call).orElse(null);
        }
        if (owner == null || call.getArguments().size() > 8) {
            return UNKNOWN;
        }
        List<MethodDeclaration> candidates = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().size() == call.getArguments().size()).toList();
        if (candidates.size() != 1) {
            return UNKNOWN;
        }
        MethodDeclaration method = candidates.getFirst();
        if (method.getBody().isEmpty() || !"String".equals(LocalTypes.typeName(method.getType()))
                || qualified && !method.isStatic()
                || !method.isStatic() && !method.isPrivate() && !method.isFinal() && !owner.hasModifier(
                        Modifier.Keyword.FINAL)
                || active.put(method, true) != null) {
            return UNKNOWN;
        }
        try {
            for (int i = 0; i < method.getParameters().size(); i++) {
                if (ConstantValues.isReassigned(method.getParameter(i))) {
                    return UNKNOWN;
                }
                arguments.put(method.getParameter(i), call.getArgument(i));
                bindings.put(method.getParameter(i), evaluate(call.getArgument(i)));
            }
            return locals.returns(method.getBody().get());
        } finally {
            method.getParameters().forEach(arguments::remove);
            method.getParameters().forEach(bindings::remove);
            active.remove(method);
        }
    }
}
