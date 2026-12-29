package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Согласованные условия выбора значений, ветвей и результатов вызовов в пределах одного пути. */
public final class BranchConditions {
    private static final int MAX_ALIASES = 8;
    private static final int MAX_FLAGS = Integer.SIZE - 1;
    private final Map<CallFrame, Map<Node, Integer>> flags = new IdentityHashMap<>();
    private final Map<CallFrame, Map<Node, Map<Object, Integer>>> selectors = new IdentityHashMap<>();
    private final Map<CallFrame, Map<Node, Integer>> nulls = new IdentityHashMap<>();
    private int count;

    public record Path(int positive, int negative) {
        public static final Path ANY = new Path(0, 0);

        public Path merge(Path other) {
            if ((positive & other.negative) != 0 || (negative & other.positive) != 0) {
                return null;
            }
            if (this == ANY || this == other) {
                return other;
            }
            return other == ANY ? this : new Path(positive | other.positive, negative | other.negative);
        }

        public Path opposite() {
            // Выбор одной метки сам исключает остальные. Обратная ветвь допускает и default.
            if (positive != 0 && negative != 0) {
                return new Path(0, positive);
            }
            return this == ANY ? this : new Path(negative, positive);
        }
    }

    public static Optional<Boolean> known(ConditionalExpr choice) {
        Optional<Boolean> constant = ConstantValues.condition(choice.getCondition());
        if (constant.isPresent()) {
            return constant;
        }
        BranchConditions paths = new BranchConditions();
        CallFrame frame = new CallFrame(choice);
        Path yes = paths.assume(choice.getCondition(), true, frame);
        if (yes == null || paths.excluded(choice, frame, yes)) {
            return Optional.of(false);
        }
        Path no = paths.assume(choice.getCondition(), false, frame);
        return no == null || paths.excluded(choice, frame, no) ? Optional.of(true) : Optional.empty();
    }

    public Path assume(Expression test, boolean truth, CallFrame frame) {
        return assume(test, truth, frame, 0);
    }

    /** Истинное И и ложное ИЛИ фиксируют обе части. Для противоположных ветвей это неверно. */
    public Path assume(Expression test, boolean truth, CallFrame frame, int depth) {
        if (depth >= MAX_ALIASES) {
            return Path.ANY;
        }
        Expression current = Nodes.unwrap(test);
        if (current instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return assume(unary.getExpression(), !truth, frame, depth + 1);
        }
        if (current instanceof BinaryExpr relation && (relation.getOperator() == BinaryExpr.Operator.AND
                || relation.getOperator() == BinaryExpr.Operator.OR)) {
            if (truth != (relation.getOperator() == BinaryExpr.Operator.AND)) {
                return Path.ANY;
            }
            Path left = assume(relation.getLeft(), truth, frame, depth + 1);
            Path right = assume(relation.getRight(), truth, frame, depth + 1);
            return left == null || right == null ? null : left.merge(right);
        }
        Path known = resolve(current, frame, depth);
        return truth ? known : known.opposite();
    }

    public Path resolve(Expression expression, CallFrame frame, int depth) {
        if (depth >= MAX_ALIASES) {
            return Path.ANY;
        }
        Expression current = Nodes.unwrap(expression);
        if (current instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return resolve(unary.getExpression(), frame, depth + 1).opposite();
        }
        if (current instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            Path match = equality(binary.getLeft(), binary.getRight(), frame, depth);
            if (match == Path.ANY) {
                match = equality(binary.getRight(), binary.getLeft(), frame, depth);
            }
            return binary.getOperator() == BinaryExpr.Operator.EQUALS ? match : match.opposite();
        }
        if (!current.isNameExpr()) {
            return Path.ANY;
        }
        Node declared = LocalTypes.findDeclaration(current).orElse(null);
        if (declared instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)) {
            Expression actual = frame.argument(parameter);
            if (actual != null && frame.outer() != null) {
                return resolve(actual, frame.outer(), depth + 1);
            }
            return flag(frame, parameter);
        }
        VariableDeclarator local = LocalTypes.stableLocal(current).orElse(null);
        if (local == null) {
            return Path.ANY;
        }
        // Сохраняем идентичность промежуточного флага, даже когда его условие не сводится к константе.
        Expression initial = local.getInitializer().map(Nodes::unwrap).orElse(current);
        if (initial != current) {
            Path alias = resolve(initial, frame, depth + 1);
            if (alias != Path.ANY) {
                return alias;
            }
        }
        return flag(frame, declared);
    }

    public Path equality(Expression subject, Expression literal, CallFrame frame, int depth) {
        Expression value = Nodes.unwrap(literal);
        if (value.isBooleanLiteralExpr()) {
            Path test = resolve(subject, frame, depth + 1);
            return value.asBooleanLiteralExpr().getValue() ? test : test.opposite();
        }
        if (value.isNullLiteralExpr()) {
            Expression name = LocalTypes.aliasReference(subject);
            Node declared = LocalTypes.findDeclaration(name).orElse(null);
            if (name.isNameExpr() && (declared instanceof Parameter && !ConstantValues.isReassigned(declared)
                    || LocalTypes.stableLocal(name).isPresent())) {
                return flag(nulls, frame, declared);
            }
            return Path.ANY;
        }
        if (!value.isIntegerLiteralExpr() && !value.isLongLiteralExpr() && !value.isCharLiteralExpr()) {
            return Path.ANY;
        }
        Expression name = LocalTypes.aliasReference(subject);
        if (!name.isNameExpr() || !ArgumentFacts.integral(name)) {
            return Path.ANY;
        }
        Node declared = LocalTypes.findDeclaration(name).orElse(null);
        if (!(declared instanceof Parameter && !ConstantValues.isReassigned(declared)
                || LocalTypes.stableLocal(name).isPresent())) {
            return Path.ANY;
        }
        Map<Object, Integer> labels = selectors.computeIfAbsent(frame, ignored -> new IdentityHashMap<>())
                .computeIfAbsent(declared, ignored -> new HashMap<>());
        return selected(labels, value);
    }

    /** Переносим только значения, однозначно заданные выбранной ветвью в вызывающем методе. */
    public ArgumentFacts facts(CallFrame frame, Path path) {
        ArgumentFacts result = new ArgumentFacts();
        flags.getOrDefault(frame, Map.of()).forEach((declaration, mask) -> {
            if ((path.positive() & mask) != 0) {
                result.assumeValue(declaration, true);
            } else if ((path.negative() & mask) != 0) {
                result.assumeValue(declaration, false);
            }
        });
        nulls.getOrDefault(frame, Map.of()).forEach((declaration, mask) -> {
            if (((path.positive() | path.negative()) & mask) != 0) {
                result.assumeNullness(declaration, (path.positive() & mask) != 0);
            }
        });
        selectors.getOrDefault(frame, Map.of()).forEach((declaration, labels) ->
                labels.forEach((value, mask) -> {
                    if ((path.positive() & mask) != 0) {
                        result.assumeValue(declaration, value);
                    } else if ((path.negative() & mask) != 0) {
                        result.assumeDifferent(declaration, value);
                    }
                }));
        return result;
    }

    /** Для независимых switch над одним неизменяемым значением разные одиночные case несовместимы. */
    public List<Path> selections(SwitchExpr choice, Expression result, CallFrame frame) {
        SwitchEntry entry = result.findAncestor(SwitchEntry.class).orElse(null);
        Expression selector = LocalTypes.aliasReference(choice.getSelector());
        Node subject = LocalTypes.findDeclaration(selector).orElse(null);
        if (entry == null || entry.getParentNode().orElse(null) != choice
                || entry.getType() == SwitchEntry.Type.STATEMENT_GROUP || !selector.isNameExpr()
                || !(subject instanceof Parameter && !ConstantValues.isReassigned(subject)
                || LocalTypes.stableLocal(selector).isPresent())) {
            return List.of(Path.ANY);
        }
        Map<Object, Integer> labels = selectors.computeIfAbsent(frame, ignored -> new IdentityHashMap<>())
                .computeIfAbsent(subject, ignored -> new HashMap<>());
        if (entry.getLabels().isEmpty()) {
            int excluded = 0;
            for (SwitchEntry sibling : choice.getEntries()) {
                for (Expression label : sibling.getLabels()) {
                    excluded |= label(labels, label);
                }
            }
            return List.of(excluded == 0 ? Path.ANY : new Path(0, excluded));
        }
        if (entry.getLabels().size() > MAX_FLAGS) {
            return List.of(Path.ANY);
        }
        return entry.getLabels().stream().map(expression -> selected(labels, expression)).toList();
    }

    public Path selected(Map<Object, Integer> labels, Expression expression) {
        int selected = label(labels, expression);
        if (selected == 0) {
            return Path.ANY;
        }
        int excluded = 0;
        for (int mask : labels.values()) {
            if (mask != selected) {
                excluded |= mask;
            }
        }
        return new Path(selected, excluded);
    }

    public int label(Map<Object, Integer> labels, Expression expression) {
        Object value = ConstantValues.evaluate(expression).orElse(null);
        if (!(value instanceof String || value instanceof Long)) {
            return 0;
        }
        Integer existing = labels.get(value);
        if (existing != null) {
            return existing;
        }
        if (count >= MAX_FLAGS) {
            return 0;
        }
        int mask = 1 << count++;
        labels.put(value, mask);
        return mask;
    }

    /** Проверяем условия в точке чтения, в том числе отбрасывающие значение ранние return. */
    public boolean excluded(Expression site, CallFrame frame, Path path) {
        return path != Path.ANY && Guards.guardedByBranch(site, (test, truth) -> {
            Path known = assume(test, truth, frame);
            return known == null || path.merge(known) == null;
        });
    }

    public Path returnPath(Node returned, Node owner, CallFrame frame) {
        Path path = Path.ANY;
        for (Node child = returned; child != owner && path != null; ) {
            Node parent = child.getParentNode().orElse(null);
            if (parent == null) {
                break;
            }
            if (parent instanceof IfStmt branch && child != branch.getCondition()) {
                path = combine(path, assume(branch.getCondition(), branch.getThenStmt() == child, frame));
            } else if (parent instanceof BlockStmt block) {
                path = before(block, child, path, frame);
            }
            child = parent;
        }
        return path;
    }

    public Path before(BlockStmt block, Node site, Path path, CallFrame frame) {
        for (Statement statement : block.getStatements()) {
            if (statement == site || path == null) {
                break;
            }
            if (statement instanceof IfStmt branch) {
                boolean thenExits = Guards.alwaysExits(branch.getThenStmt());
                boolean elseExits = branch.getElseStmt().filter(Guards::alwaysExits).isPresent();
                if (thenExits != elseExits) {
                    path = combine(path, assume(branch.getCondition(), !thenExits, frame));
                }
            }
        }
        return path;
    }

    public Path assignment(Expression source, Expression read, Node declaration, CallFrame frame) {
        Statement statement = source.findAncestor(Statement.class).orElse(null);
        if (statement == null) {
            return Path.ANY;
        }
        Node scope = statement.getParentNode().orElse(null);
        Node child = scope instanceof BlockStmt ? scope : statement;
        Path preserved = Path.ANY;
        if (child.getParentNode().orElse(null) instanceof IfStmt branch) {
            preserved = assume(branch.getCondition(), branch.getThenStmt() == child, frame);
        }
        // Чтение может быть во вложенной ветке. Ищем блок, содержащий и исходную запись, и это чтение.
        Node use = read;
        while (use != null) {
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof BlockStmt block && Nodes.isInside(source, block)) {
                return preservedUntil(source, use, declaration, frame, block, preserved);
            }
            use = parent;
        }
        return preserved;
    }

    /** На пути с безусловной перезаписью прежнее значение больше не доступно. */
    public Path preservedUntil(Expression source, Node use, Node declaration, CallFrame frame,
                               BlockStmt block, Path preserved) {
        for (Statement earlier : block.getStatements()) {
            if (earlier == use || preserved == null) {
                break;
            }
            if (earlier instanceof IfStmt guard && Evidence.before(source, guard) && !Nodes.isInside(source, guard)) {
                if (writes(guard.getThenStmt(), declaration)) {
                    preserved = combine(preserved, assume(guard.getCondition(), false, frame));
                } else if (guard.getElseStmt().filter(other -> writes(other, declaration)).isPresent()) {
                    preserved = combine(preserved, assume(guard.getCondition(), true, frame));
                }
            }
        }
        return preserved;
    }

    public static boolean writes(Statement branch, Node declaration) {
        Statement action = branch instanceof BlockStmt block && block.getStatements().size() == 1
                ? block.getStatement(0) : branch;
        return action.isExpressionStmt() && action.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == declaration;
    }

    public Path flag(CallFrame frame, Node declaration) {
        return flag(flags, frame, declaration);
    }

    public static Path combine(Path first, Path second) {
        return first == null || second == null ? null : first.merge(second);
    }

    public Path flag(Map<CallFrame, Map<Node, Integer>> index, CallFrame frame, Node declaration) {
        Map<Node, Integer> local = index.computeIfAbsent(frame, ignored -> new IdentityHashMap<>());
        Integer mask = local.get(declaration);
        if (mask == null) {
            if (count >= MAX_FLAGS) {
                return Path.ANY;
            }
            mask = 1 << count++;
            local.put(declaration, mask);
        }
        return new Path(mask, 0);
    }
}
