package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.ValueOrigins;
import ru.akvine.zond.rules.support.io.IoTypes;
import ru.akvine.zond.rules.support.io.NioTransfers;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Цикл чтения, который не заканчивается на конце потока (CWE-835, бесконечный цикл): read() в конце возвращает -1,
 * а skip() - 0, и если этого не проверить, цикл крутится вечно. Так в PDFBox и Commons Compress присланный
 * обрезанный файл вешал разбор:
 * <ul>
 *     <li>while ((n = in.read(buffer)) != 0) - конец потока -1 не равен нулю;</li>
 *     <li>while (remaining > 0) { n = in.read(buffer, 0, size); remaining -= n; } - remaining растет на -1;</li>
 *     <li>while (toSkip > 0) { toSkip -= in.skip(toSkip); } - skip() на конце возвращает 0 бесконечно.</li>
 * </ul>
 */
@Component
public class ReadLoopWithoutEofRule extends AbstractRule {
    private static final String READ = "read";
    private static final String SKIP = "skip";
    // Своя константа конца потока: if (n == EOF)
    private static final String EOF = "EOF";
    private static final Set<String> STREAM_NAMES = Set.of("in", "is", "input", "inputStream", "stream", "reader", "channel");
    private static final Set<AssignExpr.Operator> COUNTING = Set.of(AssignExpr.Operator.MINUS, AssignExpr.Operator.PLUS);

    @Override
    public String code() {
        return RuleCodes.READ_LOOP_WITHOUT_EOF_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет циклы чтения потока, которые не проверяют конец потока: read() == -1, skip() == 0";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!Evidence.named(call, READ, SKIP) || call.getScope().isEmpty()) {
                continue;
            }
            Node loop = Nodes.enclosingLoop(call).orElse(null);
            if (loop == null || Nodes.isInNestedScope(call, loop) || ConstantValues.isUnreachable(call, loop)
                    || !isStreamCall(call)) {
                continue;
            }
            problem(call, loop).ifPresent(problem -> violations.add(violation(sourceFile, call,
                    "'" + call + "' в цикле. " + problem
                            + ". Проверьте выход при обрыве потока и отсутствие прогресса")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private boolean isStreamCall(MethodCallExpr call) {
        Expression scope = Nodes.unwrap(call.getScope().orElseThrow());
        if (IoTypes.source(call) || IoTypes.channel(call)) {
            return true;
        }
        return Types.isKindOf(scope, Set.of("InputStream", "Reader", "ReadableByteChannel", "RandomAccessFile"))
                .orElseGet(() -> scope.isNameExpr() && STREAM_NAMES.contains(scope.asNameExpr().getNameAsString())
                        && LocalTypes.typeOf(scope).isEmpty());
    }

    private Optional<String> problem(MethodCallExpr call, Node loop) {
        boolean skip = SKIP.equals(call.getNameAsString());
        int end = skip ? 0 : -1;
        String reason = skip ? "skip() может вернуть 0" : "read() на конце потока вернёт -1";
        Node parent = ValueOrigins.parent(call);
        Expression compared = parent instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                ? assignment : call;
        Node check = ValueOrigins.parent(compared);
        Node result = result(call, parent);
        Expression test = NioTransfers.condition(loop);
        if (test != null && Guards.implies(test, true,
                (condition, truth) -> excludesEnd(condition, truth, call, result, end))) {
            return Optional.empty();
        }
        if (result != null && exitsAtEnd(loop, call, result, end)) {
            return Optional.empty();
        }
        if (test != null && check instanceof BinaryExpr comparison
                && (comparison == test || Nodes.isInside(comparison, test))
                && comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                && endValue(comparison, call, result, end).filter(Boolean::booleanValue).isPresent()) {
            return Optional.of(reason + ", при этом условие остаётся истинным");
        }
        for (AssignExpr update : loop.findAll(AssignExpr.class)) {
            if (!COUNTING.contains(update.getOperator()) || Nodes.isInNestedScope(update, loop)
                    || !controlsProgress(test, update) || Branches.areExclusive(call, update)) {
                continue;
            }
            if (Nodes.unwrap(update.getValue()) == call || result != null && Evidence.before(call, update)
                    && update.getValue().findAll(NameExpr.class).stream()
                    .anyMatch(name -> LocalTypes.findDeclaration(name).orElse(null) == result)) {
                return Optional.of(reason + ", а шаг счётчика не учитывает это значение");
            }
        }
        return Optional.empty();
    }

    private boolean controlsProgress(Expression test, AssignExpr update) {
        if (test == null || test.isBooleanLiteralExpr()) {
            return true;
        }
        Expression target = Nodes.unwrap(update.getTarget());
        return target.isNameExpr() && test.findAll(NameExpr.class).stream()
                .anyMatch(name -> Evidence.same(name, target));
    }

    private Node result(MethodCallExpr call, Node parent) {
        if (parent instanceof VariableDeclarator variable
                && variable.getInitializer().map(Nodes::unwrap).orElse(null) == call) {
            return variable;
        }
        if (parent instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
        }
        return null;
    }

    private boolean exitsAtEnd(Node loop, MethodCallExpr call, Node result, int end) {
        for (IfStmt branch : loop.findAll(IfStmt.class)) {
            if (!Evidence.before(call, branch) && !Nodes.isInside(call, branch.getCondition())
                    || Branches.guardedBeforeOnNormalPath(branch, call)
                    || Nodes.enclosingLoop(branch).orElse(null) != loop) {
                continue;
            }
            if (exits(branch.getThenStmt()) && Guards.implies(branch.getCondition(), false,
                    (condition, truth) -> excludesEnd(condition, truth, call, result, end))
                    || branch.getElseStmt().filter(this::exits).isPresent() && Guards.implies(branch.getCondition(), true,
                    (condition, truth) -> excludesEnd(condition, truth, call, result, end))) {
                return true;
            }
        }
        return loop.findAll(MethodCallExpr.class).stream()
                .filter(guard -> Evidence.named(guard, "isTrue", "checkState", "state", "checkArgument")
                        && !guard.getArguments().isEmpty() && Evidence.before(call, guard)
                        && !Branches.guardedBeforeOnNormalPath(guard, call))
                .anyMatch(guard -> Guards.implies(guard.getArgument(0), true,
                        (condition, truth) -> excludesEnd(condition, truth, call, result, end)));
    }

    private boolean exits(Statement action) {
        if (action.isBlockStmt()) {
            return action.asBlockStmt().getStatements().getLast().filter(this::exits).isPresent();
        }
        return action.isReturnStmt() || action.isThrowStmt() || action.isBreakStmt();
    }

    private boolean excludesEnd(Expression expression, boolean truth, MethodCallExpr call, Node result, int end) {
        return expression instanceof BinaryExpr comparison
                && endValue(comparison, call, result, end).filter(value -> value != truth).isPresent();
    }

    private Optional<Boolean> endValue(BinaryExpr comparison, MethodCallExpr call, Node result, int end) {
        boolean left = refersTo(comparison.getLeft(), call, result);
        if (!left && !refersTo(comparison.getRight(), call, result)) {
            return Optional.empty();
        }
        Expression bound = Nodes.unwrap(left ? comparison.getRight() : comparison.getLeft());
        long value = ValueOrigins.number(bound);
        if (value == Long.MIN_VALUE) {
            if (bound.isCharLiteralExpr()) {
                value = bound.asCharLiteralExpr().asChar();
            } else if (EOF.equals(Evidence.ref(bound))) {
                value = -1;
            } else {
                return Optional.empty();
            }
        }
        long a = left ? end : value;
        long b = left ? value : end;
        return switch (comparison.getOperator()) {
            case LESS -> Optional.of(a < b);
            case LESS_EQUALS -> Optional.of(a <= b);
            case GREATER -> Optional.of(a > b);
            case GREATER_EQUALS -> Optional.of(a >= b);
            case EQUALS -> Optional.of(a == b);
            case NOT_EQUALS -> Optional.of(a != b);
            default -> Optional.empty();
        };
    }

    private boolean refersTo(Expression expression, MethodCallExpr call, Node result) {
        Expression value = Nodes.unwrap(expression);
        return value == call || value instanceof AssignExpr assignment && Nodes.unwrap(assignment.getValue()) == call
                || result != null && value.isNameExpr() && LocalTypes.findDeclaration(value).orElse(null) == result;
    }
}
