package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;

import java.util.Set;

/**
 * Локальная проекция тела HTTP-сообщения. Отдельная связь на каждое имя нужна, если после
 * чтения флага одну из ссылок на сообщение заменили, а по другой по-прежнему читают тело.
 */
public record HttpBodyProjection(String name, Kind kind) {
    private static final String LINKED = "<http.projections>";

    public static boolean active(FlowState state) {
        return state.hasFacts() && state.fact(LINKED) != null;
    }

    public enum Kind {
        BODY, OPTIONAL, FLAG
    }

    public String marker() {
        return name + "<http." + kind + ">";
    }

    public String link(String owner) {
        return marker() + owner;
    }

    public boolean present(FlowState state) {
        return state.fact(marker()) != null;
    }

    public void connect(String owner, boolean positive, Node source, FlowState state) {
        if (owner.equals(name)) {
            return;
        }
        int polarity = positive ? 1 : 0;
        FlowValue value = FlowValue.number(polarity, polarity).withReason("", source);
        state.rememberRead(LINKED, FlowValue.unknown(), Set.of());
        state.rememberRead(marker(), value, Set.of(name));
        state.rememberRead(link(owner), value, Set.of(name, owner));
    }

    public void copy(String target, boolean positive, FlowState state) {
        if (!present(state)) {
            return;
        }
        HttpBodyProjection copy = new HttpBodyProjection(target, kind);
        for (String owner : state.names()) {
            FlowValue value = state.fact(link(owner));
            if (value != null) {
                copy.connect(owner, value.isConstant(1) == positive, value.origin(), state);
            }
        }
    }

    public boolean linkedTo(Set<String> owners, FlowState state) {
        if (!present(state)) {
            return false;
        }
        for (String owner : owners) {
            if (state.fact(link(owner)) != null) {
                return true;
            }
        }
        return false;
    }

    public void refine(boolean truth, Node source, FlowState state) {
        if (!present(state)) {
            return;
        }
        for (String owner : state.names()) {
            FlowValue value = state.fact(link(owner));
            if (value != null) {
                refineOwner(owner, value.isConstant(1) == truth, source, state);
                return;
            }
        }
    }

    public static void refineOwner(String owner, boolean present, Node source, FlowState state) {
        FlowValue checked = present ? FlowValue.notNull("наличие тела HTTP-сообщения проверено", source)
                : FlowValue.nullValue("по условию тело HTTP-сообщения отсутствует", source);
        Set<String> aliases = state.heap.aliases(owner, true);
        for (String alias : aliases) {
            state.learnFinalRead(alias + ".getBody()", checked, alias);
        }
        if (!active(state)) {
            return;
        }
        for (String variable : state.names()) {
            if (new HttpBodyProjection(variable, Kind.BODY).linkedTo(aliases, state)) {
                state.refine(variable, state.get(variable).withNullnessOf(checked));
            }
        }
    }
}
