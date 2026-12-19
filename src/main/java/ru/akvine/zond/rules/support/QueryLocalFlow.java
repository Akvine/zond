package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;

import java.util.Set;

import static ru.akvine.zond.rules.support.QueryFragments.EMPTY;
import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/** Восстанавливает содержимое одной переменной до конкретного чтения. */
public final class QueryLocalFlow {
    private static final Set<String> READS = Set.of("toString", "length", "isEmpty", "toArray", "indexOf", "charAt", "substring");
    private static final Set<String> WRITES = Set.of("append", "add", "insert");
    private final QueryVariants engine;

    public QueryLocalFlow(QueryVariants engine) {
        this.engine = engine;
    }

    public QueryFragments atUse(VariableDeclarator variable, Expression use, QueryFragments initial, boolean mutable) {
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || !Nodes.isInside(use, block) || Nodes.isInNestedScope(use, block)) {
            return UNKNOWN;
        }
        Local target = new Local(variable, use, mutable);
        boolean declared = false;
        QueryFragments state = initial;
        for (Statement statement : block.getStatements()) {
            if (!declared) {
                declared = statement instanceof ExpressionStmt && Nodes.isInside(variable, statement);
                continue;
            }
            state = walk(statement, target, state, 0);
            if (Nodes.isInside(use, statement)) {
                return state;
            }
        }
        return UNKNOWN;
    }

    public record Local(VariableDeclarator variable, Expression use, boolean mutable) {
        public boolean matches(Expression reference) {
            return reference instanceof NameExpr name && name.getNameAsString().equals(variable.getNameAsString())
                    && LocalTypes.findDeclaration(name).orElse(null) == variable;
        }

        public boolean touched(Node scope) {
            for (NameExpr name : scope.findAll(NameExpr.class)) {
                if (!matches(name)) {
                    continue;
                }
                Node parent = name.getParentNode().orElse(null);
                if (parent instanceof AssignExpr assignment && assignment.getTarget() == name) {
                    return true;
                }
                if (parent instanceof MethodCallExpr reader && reader.getNameAsString().equals("join")
                        && reader.getArguments().size() == 2 && reader.getArgument(1) == name
                        && reader.getScope().filter(owner -> QueryStringCalls.type(owner, "String")).isPresent()) {
                    continue;
                }
                if (mutable && (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != name
                        || !READS.contains(call.getNameAsString()))) {
                    return true;
                }
            }
            return false;
        }
    }

    public QueryFragments walk(Statement statement, Local target, QueryFragments current, int level) {
        if (!engine.step() || level > 40 || current == UNREACHABLE) {
            return current == UNREACHABLE ? current : UNKNOWN;
        }
        boolean containsUse = Nodes.isInside(target.use(), statement);
        if (statement instanceof BlockStmt block) {
            for (Statement child : block.getStatements()) {
                current = walk(child, target, current, level + 1);
                if (Nodes.isInside(target.use(), child) || current == UNREACHABLE) {
                    break;
                }
            }
            return current;
        }
        if (statement instanceof IfStmt branch) {
            Expression test = branch.getCondition();
            if (Nodes.isInside(target.use(), test) || target.use() == test) {
                return current;
            }
            if (target.touched(test)) {
                return UNKNOWN;
            }
            if (containsUse) {
                boolean yes = Nodes.isInside(target.use(), branch.getThenStmt());
                return walk(yes ? branch.getThenStmt() : branch.getElseStmt().orElseThrow(), target,
                        engine.guard(current, test, yes), level + 1);
            }
            if (!target.touched(branch) && branch.findFirst(ReturnStmt.class).isEmpty()
                    && branch.findFirst(ThrowStmt.class).isEmpty()) {
                return current;
            }
            QueryFragments yes = branch(branch.getThenStmt(), test, true, target, current, level);
            QueryFragments no = branch(branch.getElseStmt().orElse(null), test, false, target, current, level);
            return yes.union(no);
        }
        if (containsUse) {
            // Сборка на месте вызова обрабатывается самим вычислителем выражений.
            if (statement.isExpressionStmt() || statement.isReturnStmt() || statement.isThrowStmt()
                    || statement.isTryStmt() && !target.touched(statement)) {
                return current;
            }
            return target.touched(statement) ? UNKNOWN : current;
        }
        if (statement.isReturnStmt() || statement.isThrowStmt()) {
            return UNREACHABLE;
        }
        if (statement instanceof ExpressionStmt expression) {
            return change(expression.getExpression(), target, current);
        }
        return target.touched(statement) ? UNKNOWN : current;
    }

    public QueryFragments branch(Statement body, Expression condition, boolean expected, Local target,
                                 QueryFragments current, int level) {
        QueryFragments before = engine.guard(current, condition, expected);
        if (before == UNREACHABLE || body == null) {
            return before;
        }
        // Присваивание может заменить строку полностью, но условие ветки остаётся в силе.
        return engine.guard(walk(body, target, before, level + 1), condition, expected);
    }

    public QueryFragments change(Expression expression, Local target, QueryFragments current) {
        if (expression instanceof AssignExpr assignment && target.matches(assignment.getTarget())) {
            Expression rhs = assignment.getValue();
            if (target.mutable() && !rhs.isObjectCreationExpr()) {
                return UNKNOWN;
            }
            QueryFragments value = engine.assigned(target.variable(), current, rhs);
            return switch (assignment.getOperator()) {
                case ASSIGN -> value;
                case PLUS -> current.append(value);
                default -> UNKNOWN;
            };
        }
        if (target.mutable() && expression instanceof MethodCallExpr call) {
            Expression root = call;
            while (root instanceof MethodCallExpr chain && chain.getScope().isPresent()) {
                root = Nodes.unwrap(chain.getScope().get());
            }
            if (target.matches(root)) {
                if (WRITES.contains(call.getNameAsString())) {
                    return engine.assigned(target.variable(), current, call);
                }
                if (call.getNameAsString().equals("setLength") && call.getArguments().size() == 1
                        && Long.valueOf(0).equals(ConstantOperations.number(call.getArgument(0)))) {
                    return EMPTY;
                }
            }
        }
        return target.touched(expression) ? UNKNOWN : current;
    }

    public record Exit(QueryFragments values, QueryFragments paths) {}

    public QueryFragments returns(BlockStmt body) {
        Exit outcome = exits(body, EMPTY, 0);
        return outcome.paths() == UNREACHABLE ? outcome.values() : UNKNOWN;
    }

    public Exit exits(Statement statement, QueryFragments paths, int level) {
        if (paths == UNREACHABLE) {
            return new Exit(UNREACHABLE, UNREACHABLE);
        }
        if (level > 40 || !engine.step()) {
            return new Exit(UNKNOWN, UNKNOWN);
        }
        if (statement instanceof ReturnStmt result) {
            return new Exit(paths.append(result.getExpression().map(engine::evaluate).orElse(UNKNOWN)), UNREACHABLE);
        }
        if (statement.isThrowStmt()) {
            return new Exit(UNREACHABLE, UNREACHABLE);
        }
        if (statement instanceof BlockStmt block) {
            QueryFragments values = UNREACHABLE;
            for (Statement child : block.getStatements()) {
                Exit next = exits(child, paths, level + 1);
                values = values.union(next.values());
                paths = next.paths();
                if (paths == UNREACHABLE) {
                    break;
                }
            }
            return new Exit(values, paths);
        }
        if (statement instanceof IfStmt branch) {
            if (branch.findFirst(ReturnStmt.class).isEmpty() && branch.findFirst(ThrowStmt.class).isEmpty()) {
                return new Exit(UNREACHABLE, paths);
            }
            Exit yes = exits(branch.getThenStmt(), engine.guard(paths, branch.getCondition(), true), level + 1);
            QueryFragments noPaths = engine.guard(paths, branch.getCondition(), false);
            Exit no = branch.getElseStmt().map(body -> exits(body, noPaths, level + 1))
                    .orElse(new Exit(UNREACHABLE, noPaths));
            return new Exit(yes.values().union(no.values()), yes.paths().union(no.paths()));
        }
        return statement.isExpressionStmt() || statement.isEmptyStmt() ? new Exit(UNREACHABLE, paths)
                : new Exit(UNKNOWN, UNKNOWN);
    }
}
