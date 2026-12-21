package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
public class SwitchFallThroughRule extends AbstractRule {
    // Комментарий, которым проваливание помечают как намеренное
    private static final Pattern INTENTIONAL =
            Pattern.compile(".*fall(?:s|ing)?[ -]?thr(ough|u).*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Override
    public String code() {
        return RuleCodes.SWITCH_FALL_THROUGH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет case без break, из которого выполнение проваливается в следующий";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (SwitchStmt switchStmt : sourceFile.nodesOf(SwitchStmt.class)) {
            List<SwitchEntry> entries = switchStmt.getEntries();

            // У последней ветки проваливаться некуда; у веток со стрелкой (case X ->) проваливания нет
            for (int index = 0; index < entries.size() - 1; index++) {
                SwitchEntry entry = entries.get(index);
                if (entry.getType() == SwitchEntry.Type.STATEMENT_GROUP
                        && !entry.getStatements().isEmpty()
                        && !endsWithJump(entry)
                        && !usesDefaultOnFailure(entry, entries.get(index + 1))
                        && !isTailCascade(entry, entries.get(index + 1))
                        && !isMarkedIntentional(entry, entries.get(index + 1))) {
                    // Для перехода между присваиваниями показываем строку, после которой пропущен break.
                    Statement last = entry.getStatement(entry.getStatements().size() - 1);
                    violations.add(violation(sourceFile, assignment(last).isPresent() ? last : entry,
                            "Возможен переход из case в следующую ветку. Добавьте break либо пометьте"
                                    + " намеренное проваливание комментарием // fall through"));
                }
            }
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

    public boolean endsWithJump(SwitchEntry entry) {
        return isJump(entry.getStatements().get(entry.getStatements().size() - 1));
    }

    private boolean usesDefaultOnFailure(SwitchEntry entry, SwitchEntry next) {
        if (!next.getLabels().isEmpty() || next.getStatements().isEmpty()
                || !(entry.getStatements().getLast().orElseThrow() instanceof TryStmt attempt)
                || attempt.getFinallyBlock().isPresent() || attempt.getCatchClauses().isEmpty()
                || attempt.getTryBlock().getStatements().size() != 2
                || !attempt.getTryBlock().getStatement(1).isBreakStmt()) {
            return false;
        }
        AssignExpr fallback = assignment(next.getStatement(0)).orElse(null);
        return fallback != null && fallback.getTarget().isNameExpr()
                && LocalTypes.findDeclaration(fallback.getTarget()).orElse(null) instanceof VariableDeclarator result
                && result.getInitializer().isEmpty()
                && result.getParentNode().filter(VariableDeclarationExpr.class::isInstance).isPresent()
                && assignment(attempt.getTryBlock().getStatement(0))
                        .filter(write -> write.getTarget().equals(fallback.getTarget())).isPresent()
                && attempt.getCatchClauses().stream().allMatch(handler ->
                        handler.getBody().getStatements().size() == 1
                        && handler.getBody().getStatement(0).isExpressionStmt()
                        && handler.getBody().getStatement(0).asExpressionStmt().getExpression() instanceof MethodCallExpr call
                        && Loggers.isLogCall(call));
    }

    // Из команды нельзя выйти к следующей: break, return, throw, а также if / else и try, все ветки которых
    // так заканчиваются - if (x) { return a; } else { return b; }
    public boolean isJump(Statement statement) {
        if (statement.isBlockStmt()) {
            NodeList<Statement> statements = statement.asBlockStmt().getStatements();
            return !statements.isEmpty() && isJump(statements.get(statements.size() - 1));
        }
        if (statement.isIfStmt()) {
            IfStmt branch = statement.asIfStmt();
            return branch.getElseStmt().isPresent() && isJump(branch.getThenStmt()) && isJump(branch.getElseStmt().get());
        }
        if (statement.isTryStmt()) {
            TryStmt attempt = statement.asTryStmt();
            boolean allBranches = isJump(attempt.getTryBlock())
                    && attempt.getCatchClauses().stream().allMatch(clause -> isJump(clause.getBody()));
            return allBranches || attempt.getFinallyBlock().filter(this::isJump).isPresent();
        }
        if (statement.isSynchronizedStmt()) {
            return isJump(statement.asSynchronizedStmt().getBody());
        }
        return statement.isBreakStmt() || statement.isReturnStmt() || statement.isThrowStmt()
                || statement.isContinueStmt() || statement.isYieldStmt();
    }

    /**
     * case 15: k2 ^= tail[14] << 48; case 14: k2 ^= tail[13] << 40; ...: разбор хвоста в хеш-функциях
     * (MurmurHash) - каждая ветка добавляет свой байт и нарочно переходит к следующей по убыванию
     */
    public boolean isTailCascade(SwitchEntry entry, SwitchEntry next) {
        if (label(entry).isEmpty() || label(next).isEmpty() || label(next).get() != label(entry).get() - 1) {
            return false;
        }
        // Сам порядок номеров ничего не говорит о намерении автора. Отличаем запись в
        // соседние ячейки от накопления результата (xor, сдвиги, суммирование).
        Statement last = entry.getStatement(entry.getStatements().size() - 1);
        Optional<AssignExpr> current = assignment(last);
        if (current.isEmpty() || next.getStatements().isEmpty()) {
            return true;
        }
        Optional<AssignExpr> following = assignment(next.getStatement(0));
        return following.isEmpty() || accumulating(current.get()) || accumulating(following.get())
                || readsSuccessiveElements(current.get(), following.get());
    }

    // Необязательные аргументы часто разбирают от последнего к первому. Если соседние
    // ветки читают один и тот же индекс или перезаписывают одну цель, защиту не применяем.
    public boolean readsSuccessiveElements(AssignExpr current, AssignExpr following) {
        if (current.getTarget().equals(following.getTarget())
                || !(Nodes.unwrap(current.getValue()) instanceof ArrayAccessExpr first)
                || !(Nodes.unwrap(following.getValue()) instanceof ArrayAccessExpr second)
                || !first.getName().equals(second.getName())) {
            return false;
        }
        Optional<Integer> left = literalIndex(first);
        Optional<Integer> right = literalIndex(second);
        return left.isPresent() && right.isPresent() && left.get() - 1 == right.get();
    }

    public Optional<Integer> literalIndex(ArrayAccessExpr access) {
        Expression index = Nodes.unwrap(access.getIndex());
        if (!index.isIntegerLiteralExpr()) {
            return Optional.empty();
        }
        return Optional.of(index.asIntegerLiteralExpr().asNumber().intValue());
    }

    public boolean accumulating(AssignExpr write) {
        Expression target = write.getTarget();
        // Заполнение массива по убывающим индексам и запись вида h = h ^ byte.
        return target.isArrayAccessExpr()
                || write.getValue().findFirst(Expression.class, target::equals).isPresent();
    }

    public Optional<AssignExpr> assignment(Statement statement) {
        if (statement.isBlockStmt() && statement.asBlockStmt().getStatements().size() == 1) {
            return assignment(statement.asBlockStmt().getStatement(0));
        }
        if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr write
                && write.getOperator() == AssignExpr.Operator.ASSIGN) {
            return Optional.of(write);
        }
        return Optional.empty();
    }

    public Optional<Integer> label(SwitchEntry entry) {
        if (entry.getLabels().size() != 1 || !entry.getLabels().get(0).isIntegerLiteralExpr()) {
            return Optional.empty();
        }
        return Optional.of(entry.getLabels().get(0).asIntegerLiteralExpr().asNumber().intValue());
    }

    public boolean isMarkedIntentional(SwitchEntry entry, SwitchEntry next) {
        // JavaParser может привязать комментарий в конце строки к case, к оператору
        // или к самому switch. Комментарий перед предыдущей меткой сюда не относится.
        return entry.getAllContainedComments().stream().anyMatch(this::intentional)
                || next.getComment().filter(this::intentional)
                .filter(comment -> betweenLabels(comment, entry, next)).isPresent()
                || entry.getComment().filter(this::intentional)
                .filter(comment -> betweenLabels(comment, entry, next)).isPresent()
                || entry.getParentNode().stream().flatMap(parent -> parent.getOrphanComments().stream())
                .anyMatch(comment -> intentional(comment) && betweenLabels(comment, entry, next));
    }

    public boolean intentional(Comment comment) {
        return INTENTIONAL.matcher(comment.getContent()).matches();
    }

    public boolean betweenLabels(Comment comment, SwitchEntry entry, SwitchEntry next) {
        return comment.getBegin().filter(position -> entry.getBegin().filter(position::isAfter).isPresent()
                && next.getBegin().filter(position::isBefore).isPresent()).isPresent();
    }
}
