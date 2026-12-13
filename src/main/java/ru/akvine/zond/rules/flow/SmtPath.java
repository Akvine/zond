package ru.akvine.zond.rules.flow;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

/** Только необходимые условия пути. При исчерпании бюджета можно безопасно забыть часть условий. */
record SmtPath(List<Fact> facts) {
    static final SmtPath EMPTY = new SmtPath(List.of());
    private static final int MAX_FACTS = 16;
    private static final int MAX_CHOICE = 48;

    boolean tracksNullness(String name) {
        if (facts.isEmpty()) return false;
        Input input = new Input(name, Kind.NULLNESS);
        for (Fact fact : facts) if (fact.complex() && fact.inputs().contains(input)) return true;
        return false;
    }

    SmtPath assume(Fact fact) {
        if (fact == null || facts.contains(fact)) return this;
        List<Fact> next = new ArrayList<>(facts);
        if (next.size() == MAX_FACTS) next.removeFirst();
        next.add(fact);
        return new SmtPath(List.copyOf(next));
    }

    SmtPath forget(String name) {
        for (Fact fact : facts) {
            if (fact.mentions(name)) return new SmtPath(facts.stream().filter(f -> !f.mentions(name)).toList());
        }
        return this;
    }

    SmtPath join(SmtPath other, boolean allowChoice) {
        if (this == other || facts.equals(other.facts)) return this;
        if (facts.isEmpty() || other.facts.isEmpty()) return EMPTY;
        List<Fact> common = new ArrayList<>(facts);
        common.retainAll(other.facts);
        if (common.size() == facts.size()) return this;
        if (common.size() == other.facts.size()) return other;
        if (allowChoice) {
            List<Fact> a = new ArrayList<>(facts), b = new ArrayList<>(other.facts);
            a.removeAll(common);
            b.removeAll(common);
            Set<Input> inputs = new HashSet<>();
            int cost = 1;
            for (var group : List.of(a, b)) {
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
    List<Fact> relevant(Fact goal) {
        if (facts.isEmpty()) return List.of();
        Set<Input> inputs = new HashSet<>(goal.inputs());
        List<Fact> relevant = new ArrayList<>();
        boolean grew;
        do {
            grew = false;
            for (Fact fact : facts) {
                if (java.util.Collections.disjoint(inputs, fact.inputs()) || relevant.contains(fact)) continue;
                relevant.add(fact);
                grew |= inputs.addAll(fact.inputs());
            }
        } while (grew);
        return List.copyOf(relevant);
    }
}
