package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

import java.util.HashMap;
import java.util.Map;

/**
 * Версия локальной переменной хранит выражение в терминах исходных аргументов.
 * Перезапись аргумента не меняет ранее сохранённое выражение. При несовпадающих
 * определениях после слияния используются обычные диапазоны и условия пути.
 */
final class SsaValues {
    private final Map<String, Term> definitions = new HashMap<>();
    private final Map<String, Comparison> tests = new HashMap<>();

    public void parameter(String name, String type) {
        if (INTEGRAL.contains(type)) {
            definitions.put(name, new Input(name, type.equals("long") ? Kind.LONG : Kind.INT));
        }
    }

    public Term resolve(Term term) {
        return SymbolicSummary.substitute(term, definitions);
    }

    public Comparison resolve(Comparison test) {
        return SymbolicSummary.substitute(test, definitions);
    }

    public Term get(String name) {
        return definitions.get(name);
    }

    public Comparison condition(String name) {
        return tests.get(name);
    }

    public void define(String name, Term value) {
        if (value != null && SymbolicSummary.collect(value, null, 32) <= 32) {
            definitions.put(name, value);
        }
    }

    public void defineTest(String name, Comparison value) {
        if (value != null) {
            tests.put(name, value);
        }
    }

    public void forget(String name) {
        definitions.remove(name);
        tests.remove(name);
    }

    public void adopt(SsaValues other) {
        definitions.clear();
        definitions.putAll(other.definitions);
        tests.clear();
        tests.putAll(other.tests);
    }

    public void join(SsaValues first, SsaValues second) {
        first.definitions.forEach((name, term) -> {
            if (term.equals(second.definitions.get(name))) {
                definitions.put(name, term);
            }
        });
        first.tests.forEach((name, test) -> {
            if (test.equals(second.tests.get(name))) {
                tests.put(name, test);
            }
        });
    }

    // φ-узел хранит версии с обеих дуг в терминах исходных аргументов метода.
    public void mergeBranches(Comparison condition, SsaValues yes, SsaValues no) {
        if (condition == null) {
            return;
        }
        yes.definitions.forEach((name, first) -> {
            Term second = no.get(name);
            if (second != null && !first.equals(second)) {
                define(name, new Select(condition, first, second));
            }
        });
        yes.tests.forEach((name, first) -> {
            Comparison second = no.condition(name);
            if (second == null || first.equals(second)) {
                return;
            }
            Literal zero = new Literal(0, false);
            Literal one = new Literal(1, false);
            Term phi = new Select(condition, new Select(first, one, zero), new Select(second, one, zero));
            if (SymbolicSummary.collect(phi, null, 48) <= 48) {
                defineTest(name, new Comparison(phi, com.github.javaparser.ast.expr.BinaryExpr.Operator.EQUALS, one));
            }
        });
    }

    public boolean sameAs(SsaValues other) {
        return definitions.equals(other.definitions) && tests.equals(other.tests);
    }
}
