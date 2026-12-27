package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlChecks.Kind;
import ru.akvine.zond.rules.support.cql.CqlChecks.Sink;

import java.util.List;
import java.util.Set;

/** Проверка присваивания колонки целиком, по индексу или через операции добавления и удаления. */
public final class CqlAssignment {
    private CqlAssignment() {
    }

    public static boolean valid(CqlTokens expression, CqlType type, Sink sink) {
        int assign = expression.find(1, "=");
        if (assign < 0 || type.name().isEmpty()) {
            return true;
        }
        CqlTokens value = expression.after(assign);
        boolean indexed = expression.is(1, "[");
        int operator = value.until(1, Set.of("+", "-"));
        boolean direct = operator == value.size() || value.is(0, "-") || value.is(0, "+") || value.uuid();
        if (type.counter()) {
            if (direct) {
                sink.report(Kind.COUNTER_WRITE, "Счётчик допускает только прибавление и вычитание относительно его значения.");
                return false;
            }
            if (operator != 1 || !value.name(0).equals(expression.name(0))) {
                return invalid(sink);
            }
            return CqlValues.check(value.after(operator), type, sink);
        }
        if (type.frozen() && type.collection() && (!direct || indexed)) {
            sink.report(Kind.FROZEN_WRITE, "Замороженную коллекцию можно заменить только целиком.");
            return false;
        }
        if (indexed) {
            CqlTokens key = expression.range(2, expression.close(1));
            if (type.name().equals("map")) {
                return CqlValues.check(key, type.part(0), sink) && CqlValues.check(value, type.part(1), sink);
            }
            if (type.name().equals("list")) {
                return CqlValues.check(key, CqlType.INT, sink) && CqlValues.check(value, type.part(0), sink);
            }
            return invalid(sink);
        }
        if (direct) {
            return CqlValues.check(value, type, sink);
        }
        String column = expression.name(0);
        if (operator == 1 && value.name(0).equals(column)) {
            if (!type.collection()) {
                return invalid(sink);
            }
            CqlType expected = type;
            if (value.is(operator, "-") && type.name().equals("map")) {
                expected = new CqlType("set", List.of(type.part(0)), false);
            }
            return CqlValues.check(value.after(operator), expected, sink);
        }
        if (value.name(operator + 1).equals(column)) {
            if (!type.name().equals("list") || value.is(operator, "-")) {
                return invalid(sink);
            }
            return CqlValues.check(value.range(0, operator), type, sink);
        }
        if (!value.name(0).isEmpty() && operator == 1) {
            return invalid(sink);
        }
        return true;
    }

    private static boolean invalid(Sink sink) {
        sink.report(Kind.ASSIGNMENT, "Форма обновления не соответствует типу колонки. "
                + "Проверьте указанное поле, допустимость операции и обращения по индексу.");
        return false;
    }
}
