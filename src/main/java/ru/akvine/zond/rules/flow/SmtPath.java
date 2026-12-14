package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Только необходимые условия пути. При исчерпании бюджета можно безопасно забыть часть условий. */
record SmtPath(List<Fact> facts) {
    static final SmtPath EMPTY = new SmtPath(List.of());
    private static final int MAX_FACTS = 16;
    private static final int MAX_CHOICE = 48;

    public boolean tracksNullness(String name) {
        if (facts.isEmpty()) {
            return false;
        }
        Input input = new Input(name, Kind.NULLNESS);
        for (Fact fact : facts) {
            if (fact.complex() && fact.inputs().contains(input)) {
                return true;
            }
        }
        return false;
    }

    public SmtPath assume(Fact fact) {
        if (fact == null || facts.contains(fact)) {
            return this;
        }
        List<Fact> next = new ArrayList<>(facts);
        if (next.size() == MAX_FACTS) {
            next.removeFirst();
        }
        next.add(fact);
        return new SmtPath(List.copyOf(next));
    }

    public SmtPath forget(String name) {
        if (facts.stream().noneMatch(f -> f.mentions(name))) {
            return this;
        }
        // Смена версии локальной переменной не отменяет следствий для остальных входов.
        // Для y = x+1, y*z == 0 сохраняем (x+1)*z == 0 даже после записи в y.
        Fact definition = null;
        Input old = null;
        Term value = null;
        for (Fact fact : facts) {
            if (!(fact.condition() instanceof Comparison c)
                    || c.op() != com.github.javaparser.ast.expr.BinaryExpr.Operator.EQUALS
                    || !(c.left() instanceof Input input)
                    || !input.name().equals(name)
                    || input.kind() != Kind.INT && input.kind() != Kind.LONG) {
                continue;
            }
            HashSet<Input> dependencies = new HashSet<Input>();
            if (SymbolicSummary.collect(c.right(), dependencies, 32) > 32
                    || dependencies.stream().anyMatch(i -> i.name().equals(name))) {
                continue;
            }
            old = input;
            definition = fact;
            value = SymbolicSummary.cast(input.kind() == Kind.LONG ? "long" : "int", c.right());
            break;
        }
        List<Fact> kept = new ArrayList<>();
        for (Fact fact : facts) {
            if (!fact.mentions(name)) {
                kept.add(fact);
                continue;
            }
            if (definition == null
                    || fact == definition
                    || !fact.inputs().contains(old)
                    || !(fact.condition() instanceof Comparison test)) {
                continue;
            }
            HashMap<String, Term> mapping = new HashMap<String, Term>();
            for (Input i : fact.inputs()) {
                mapping.put(i.name(), i);
            }
            if (mapping.size() != fact.inputs().size()) {
                continue;
            }
            mapping.put(name, value);
            Comparison projected = SymbolicSummary.substitute(test, mapping);
            if (projected == null) {
                continue;
            }
            HashSet<Input> inputs = new HashSet<Input>();
            int cost = 1
                    + SymbolicSummary.collect(projected.left(), inputs, 48)
                    + SymbolicSummary.collect(projected.right(), inputs, 48);
            if (cost <= 48
                    && !inputs.isEmpty()
                    && inputs.stream().noneMatch(i -> i.name().equals(name))) {
                kept.add(new Fact(projected, Set.copyOf(inputs), cost, true));
            }
        }
        return kept.isEmpty() ? EMPTY : new SmtPath(List.copyOf(kept));
    }

    public SmtPath join(SmtPath other, boolean allowChoice) {
        if (this == other || facts.equals(other.facts)) {
            return this;
        }
        if (facts.isEmpty() || other.facts.isEmpty()) {
            return EMPTY;
        }
        List<Fact> common = new ArrayList<>(facts);
        common.retainAll(other.facts);
        if (common.size() == facts.size()) {
            return this;
        }
        if (common.size() == other.facts.size()) {
            return other;
        }
        if (allowChoice) {
            List<Fact> a = new ArrayList<>(facts), b = new ArrayList<>(other.facts);
            a.removeAll(common);
            b.removeAll(common);
            Set<Input> inputs = new HashSet<>();
            int cost = 1;
            for (List<Fact> group : List.of(a, b)) {
                for (Fact fact : group) {
                    inputs.addAll(fact.inputs());
                    cost += fact.cost();
                }
            }
            if (cost <= MAX_CHOICE && inputs.size() <= 8 && inputs.size() > 1) {
                common.add(new Fact(new Choice(List.copyOf(a), List.copyOf(b)), Set.copyOf(inputs), cost, true));
            }
        }
        return new SmtPath(List.copyOf(common));
    }

    /** Не отправляем в Z3 несвязанные проверки из того же метода. */
    public List<Fact> relevant(Fact goal) {
        if (facts.isEmpty()) {
            return List.of();
        }
        Set<Input> inputs = new HashSet<>(goal.inputs());
        List<Fact> relevant = new ArrayList<>();
        boolean grew;
        do {
            grew = false;
            for (Fact fact : facts) {
                if (java.util.Collections.disjoint(inputs, fact.inputs()) || relevant.contains(fact)) {
                    continue;
                }
                relevant.add(fact);
                grew |= inputs.addAll(fact.inputs());
            }
        } while (grew);
        return List.copyOf(relevant);
    }
}
