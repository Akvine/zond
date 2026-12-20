package ru.akvine.zond.rules.flow;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static ru.akvine.zond.rules.flow.SmtBackend.Query;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

/** Достаточные условия. Достижимость пути отдельно подтверждает SmtWitness. */
public final class SmtImplications {
    private SmtImplications() {
    }

    public static boolean implies(Query query, boolean truth) {
        if (query.goal() instanceof InBounds bounds) {
            return truth && (guardedIndex(query, bounds) || completeBlock(query, bounds));
        }
        if (!(query.goal() instanceof Comparison test)
                || !(test.left() instanceof Input divisor)
                || !(test.right() instanceof Literal zero) || zero.value() != 0
                || !(test.op() == NOT_EQUALS && truth || test.op() == EQUALS && !truth)) {
            return false;
        }
        // Нормальное вычисление уже выполненного деления невозможно при нулевом делителе.
        for (Fact fact : query.path()) {
            if (fact.condition() instanceof Comparison required
                    && (dividesBy(required.left(), divisor) || dividesBy(required.right(), divisor))) {
                return true;
            }
        }
        return false;
    }

    private static boolean guardedIndex(Query query, InBounds bounds) {
        if (!(bounds.index() instanceof Input index) || index.kind() != Kind.INT
                || query.domains().get(index).min() < 0) {
            return false;
        }
        for (Fact fact : query.path()) {
            if (fact.condition() instanceof Comparison guard && guard.op() == LESS
                    && guard.left().equals(index) && guard.right().equals(bounds.length())) {
                return true;
            }
        }
        return false;
    }

    private static boolean dividesBy(Term term, Input divisor) {
        if (term instanceof Cast cast) {
            return dividesBy(cast.value(), divisor);
        }
        if (term instanceof Operation operation) {
            if ((operation.op() == DIVIDE || operation.op() == REMAINDER)
                    && operation.right().equals(divisor)) {
                return true;
            }
            return dividesBy(operation.left(), divisor) || dividesBy(operation.right(), divisor);
        }
        // Ветви Select и Choice могут не выполниться.
        return false;
    }

    /**
     * Для полных блоков k > 0, 0 <= i < length / k и 0 <= offset < k
     * произведение i*k и сумма i*k+offset лежат в [0, length), без переполнения int.
     */
    private static boolean completeBlock(Query query, InBounds bounds) {
        if (!(bounds.length() instanceof Input length) || length.kind() != Kind.LENGTH) {
            return false;
        }
        Term product = bounds.index();
        long offset = 0;
        if (product instanceof Operation sum && sum.op() == PLUS && sum.right() instanceof Literal value) {
            offset = value.wide() ? value.value() : (int) value.value();
            product = sum.left();
        }
        if (!(product instanceof Operation multiply) || multiply.op() != MULTIPLY) {
            return false;
        }
        Term factor = multiply.left() instanceof Literal ? multiply.left() : multiply.right();
        Term variable = multiply.left() instanceof Literal ? multiply.right() : multiply.left();
        if (!(factor instanceof Literal step) || step.value() <= 0 || step.value() > Integer.MAX_VALUE
                || !(variable instanceof Input index) || index.kind() != Kind.INT
                || offset < 0 || offset >= step.value() || query.domains().get(index).min() < 0) {
            return false;
        }
        for (Fact fact : query.path()) {
            if (fact.condition() instanceof Comparison bound && bound.op() == LESS
                    && bound.left().equals(index) && countsBlocks(query, bound.right(), length, step)) {
                return true;
            }
        }
        return false;
    }

    private static boolean countsBlocks(Query query, Term limit, Input length, Literal step) {
        if (isQuotient(limit, length, step)) {
            return true;
        }
        for (Fact fact : query.path()) {
            if (fact.condition() instanceof Comparison assignment && assignment.op() == EQUALS
                    && assignment.left().equals(limit) && isQuotient(assignment.right(), length, step)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isQuotient(Term term, Input length, Literal step) {
        if (term instanceof Cast cast && ("int".equals(cast.type()) || "long".equals(cast.type()))) {
            term = cast.value();
        }
        return term instanceof Operation operation && operation.op() == DIVIDE
                && operation.left().equals(length) && operation.right().equals(step);
    }
}
