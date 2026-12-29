package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

/** Приводит обращения и проверки к одной границе. Для substring последний допустимый индекс равен длине. */
public record TextCursor(MethodCallExpr access, Expression text, TextCounter counter, long offset) {
    public record Requirement(long minimum, Boundary problem) {
        public static final Requirement NONE = new Requirement(0, Boundary.UNKNOWN);

        public boolean invalid() {
            return problem != Boundary.UNKNOWN;
        }
    }

    public static Requirement required(MethodCallExpr call) {
        Requirement required = Requirement.NONE;
        for (Expression argument : call.getArguments()) {
            if (argument.isLiteralExpr()) {
                continue;
            }
            InclusiveArrayBound.Term index = term(argument);
            if (!(index.base() instanceof NameExpr name)) {
                continue;
            }
            Node declared = LocalTypes.findDeclaration(name).orElse(null);
            TextCounter counter = TextCounter.of(call, declared);
            if (counter == null) {
                continue;
            }
            boolean character = call.getNameAsString().equals("charAt") || call.getNameAsString().equals("codePointAt");
            long offset = index.offset() - (character ? 0 : 1);
            TextCursor cursor = new TextCursor(call, call.getScope().orElseThrow(), counter, offset);
            Requirement current = cursor.required();
            if (current.invalid()) {
                return current;
            }
            if (current.minimum() > required.minimum()) {
                required = current;
            }
        }
        return required;
    }

    /** Вложенные смещения и неизменяемые снимки счётчика, например int next = i + 1. */
    public static InclusiveArrayBound.Term term(Expression expression) {
        long offset = 0;
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < 8; step++) {
            current = LocalTypes.initialExpression(current);
            if (!(current instanceof BinaryExpr binary) || binary.getOperator() != BinaryExpr.Operator.PLUS
                    && binary.getOperator() != BinaryExpr.Operator.MINUS) {
                break;
            }
            boolean add = binary.getOperator() == BinaryExpr.Operator.PLUS;
            Long delta = ConstantOperations.number(binary.getRight());
            Expression next = binary.getLeft();
            if (delta == null && add) {
                delta = ConstantOperations.number(binary.getLeft());
                next = binary.getRight();
            }
            if (delta == null || !TextWindow.Position.fits(delta)) {
                break;
            }
            offset += add ? delta : -delta;
            current = Nodes.unwrap(next);
        }
        return new InclusiveArrayBound.Term(current, offset);
    }

    public Requirement required() {
        if (canFallBelowStart()) {
            return new Requirement(0, Boundary.LOWER);
        }
        if (proven(Boundary.STRICT) || stopsAtEnd()) {
            return Requirement.NONE;
        }
        if (proven(Boundary.INCLUSIVE)) {
            return proven(Boundary.SKIPPED) ? Requirement.NONE : new Requirement(0, Boundary.INCLUSIVE);
        }
        if (proven(Boundary.BEYOND)) {
            return new Requirement(0, Boundary.BEYOND);
        }
        Long maximum = counter.maximum();
        if (maximum == null || maximum + offset < 0 || !TextWindow.Position.fits(maximum + offset)) {
            return Requirement.NONE;
        }
        return new Requirement(maximum + offset + 1, Boundary.UNKNOWN);
    }

    public boolean proven(Boundary expected) {
        return Guards.isProven(access, (condition, truth) -> relation(condition, truth) == expected, call -> false);
    }

    public boolean canFallBelowStart() {
        String operation = access.getNameAsString();
        long needed = -offset - (operation.equals("substring") || operation.equals("subSequence") ? 1 : 0);
        if (needed <= 0) {
            return false;
        }
        Long minimum = counter.minimum();
        return minimum != null && minimum < needed && !Guards.isProven(access,
                (test, truth) -> test instanceof BinaryExpr comparison
                        && MinimumLength.atLeast(comparison, truth, counter::refersToCounter, needed, true),
                call -> false);
    }

    /** Запрет равенства достаточен, если единичный шаг не перепрыгивает границу и проверка завершает цикл. */
    public boolean stopsAtEnd() {
        if (counter.step() != 1 || counter.first() != 0 || offset != 0
                || !InclusiveArrayBound.stable(LocalTypes.findDeclaration(text).orElse(null))
                || !(counter.loop().getBody() instanceof BlockStmt block) || block.getStatements().isEmpty()
                || !(block.getStatement(0) instanceof IfStmt guard) || Nodes.isInside(access, guard)
                || relation(Nodes.unwrap(guard.getCondition()), false) != Boundary.SKIPPED) {
            return false;
        }
        Statement action = guard.getThenStmt();
        if (action instanceof BlockStmt branch && branch.getStatements().size() == 1) {
            action = branch.getStatement(0);
        }
        return action.isBreakStmt() || action.isReturnStmt() || action.isThrowStmt();
    }

    public Boundary relation(Expression condition, boolean truth) {
        if (!(condition instanceof BinaryExpr comparison)) {
            return Boundary.UNKNOWN;
        }
        BinaryExpr.Operator operator = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        InclusiveArrayBound.Term variable = term(comparison.getLeft());
        InclusiveArrayBound.Term limit = term(comparison.getRight());
        if (!counter.refersToCounter(variable.base())) {
            if (!counter.refersToCounter(limit.base())) {
                return Boundary.UNKNOWN;
            }
            InclusiveArrayBound.Term other = variable;
            variable = limit;
            limit = other;
            operator = ShiftBounds.reverse(operator);
        }
        if (!TextWindow.Position.lengthOf(limit.base(), text)) {
            return Boundary.UNKNOWN;
        }
        long difference = variable.offset() - offset - limit.offset();
        return switch (operator) {
            case LESS -> upper(difference + 1);
            case LESS_EQUALS, EQUALS -> upper(difference);
            case NOT_EQUALS -> difference == 0 ? Boundary.SKIPPED : Boundary.UNKNOWN;
            default -> Boundary.UNKNOWN;
        };
    }

    public static Boundary upper(long difference) {
        if (difference < 0) {
            return Boundary.BEYOND;
        }
        return difference == 0 ? Boundary.INCLUSIVE : Boundary.STRICT;
    }

    public enum Boundary { UNKNOWN, LOWER, STRICT, INCLUSIVE, BEYOND, SKIPPED }
}
