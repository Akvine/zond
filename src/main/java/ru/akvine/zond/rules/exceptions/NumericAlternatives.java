package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.text.StringBranches;

import java.util.function.Predicate;

/** Сводка для одного вызова. Сохраняет точки происхождения ошибок без содержимого входных строк. */
public record NumericAlternatives(Expression absent, Expression invalid, boolean valid, boolean unknown) {
    public static final NumericAlternatives ACCEPTED = new NumericAlternatives(null, null, true, false);
    public static final NumericAlternatives UNKNOWN = new NumericAlternatives(null, null, false, true);

    public static NumericAlternatives at(MethodCallExpr parse) {
        return at(parse, parse.getArgument(0), branch -> true);
    }

    public static NumericAlternatives at(MethodCallExpr parse, Expression input, Predicate<StringBranches.Value> allowed) {
        return at(parse, StringBranches.possible(input), allowed);
    }

    public static NumericAlternatives at(MethodCallExpr parse, StringBranches.Alternatives alternatives,
                                         Predicate<StringBranches.Value> allowed) {
        Expression absent = null;
        Expression invalid = null;
        boolean valid = false;
        boolean unknown = alternatives.incomplete();
        for (StringBranches.Value branch : alternatives.values()) {
            if (!allowed.test(branch)) {
                valid = true;
                continue;
            }
            Expression value = branch.origin();
            if (branch.absent()) {
                absent = value;
                continue;
            }
            String text = branch.text() == null ? NumericText.literal(value).orElse(null) : branch.text();
            switch (NumericText.checkAlternative(parse, text)) {
                case VALID -> valid = true;
                case INVALID -> invalid = value;
                case UNKNOWN, MAY_OVERFLOW -> unknown = true;
            }
        }
        return new NumericAlternatives(absent, invalid, valid, unknown);
    }

    public NumericAlternatives merge(NumericAlternatives other) {
        return new NumericAlternatives(absent == null ? other.absent : absent,
                invalid == null ? other.invalid : invalid, valid || other.valid, unknown || other.unknown);
    }

    public NumericAlternatives handled(boolean catchesNull, boolean catchesFormat) {
        boolean covered = valid || catchesNull && absent != null || catchesFormat && (invalid != null || unknown);
        return new NumericAlternatives(catchesNull ? null : absent, catchesFormat ? null : invalid,
                covered, !catchesFormat && unknown);
    }

    public boolean alwaysNull() {
        return absent != null && invalid == null && !valid && !unknown;
    }

    public boolean alwaysInvalidText() {
        return invalid != null && absent == null && !valid && !unknown;
    }
}
