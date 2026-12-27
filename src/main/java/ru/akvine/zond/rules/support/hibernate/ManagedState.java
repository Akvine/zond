package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;

/** Восстанавливает режим проверки изменений у конкретного экземпляра от загрузки до flush. */
public final class ManagedState {
    private static final Set<String> END_CONTEXT = Set.of("clear", "close");
    private static final Set<String> UNMANAGE = Set.of("detach", "evict", "remove", "delete");
    private static final Set<String> OPTIONS = Set.of("refresh", "setReadOnly", "setDefaultReadOnly");

    public enum Tracking {
        MANAGED, READ_ONLY, DETACHED, UNKNOWN
    }

    public record Outcome(Tracking tracking, MethodCallExpr cause) {
        public static Outcome managed() {
            return new Outcome(Tracking.MANAGED, null);
        }

        public static Outcome unknown() {
            return new Outcome(Tracking.UNKNOWN, null);
        }
    }

    private final MethodCallExpr load;
    private final Node change;
    private final Set<Node> instances = Collections.newSetFromMap(new IdentityHashMap<>());
    private Outcome defaultTracking = Outcome.managed();
    private Outcome current;
    private Outcome lost;

    private ManagedState(MethodCallExpr load, Node change) {
        this.load = load;
        this.change = change;
    }

    public static Outcome until(MethodCallExpr load, Node change, Node sync, Node session, List<MethodCallExpr> calls) {
        if (!OrmCalls.readsKey(load)) {
            return Outcome.managed();
        }
        ManagedState state = new ManagedState(load, change);
        for (MethodCallExpr event : calls) {
            String name = event.getNameAsString();
            if (!(END_CONTEXT.contains(name) || UNMANAGE.contains(name) || OPTIONS.contains(name)
                    || OrmCalls.readsKey(event))) {
                continue;
            }
            if (sync instanceof MethodCallExpr && !Evidence.before(event, sync)
                    || Branches.areExclusive(event, change)
                    || event != load && !Evidence.before(event, load) && !Evidence.before(load, event)
                    || OrmCalls.session(event) != session) {
                continue;
            }
            state.apply(event);
        }
        return state.outcome();
    }

    private Outcome outcome() {
        if (current == null || current.tracking() == Tracking.UNKNOWN) {
            return Outcome.unknown();
        }
        if (current.tracking() == Tracking.DETACHED) {
            return current;
        }
        return lost != null ? lost : current;
    }

    private void apply(MethodCallExpr event) {
        String name = event.getNameAsString();
        if (name.equals("setDefaultReadOnly") && event.getArguments().size() == 1) {
            defaultTracking = mode(event, load);
            return;
        }
        if (OrmCalls.readsKey(event)) {
            if (event == load || sameKey(event)) {
                if (current == null) {
                    current = defaultTracking;
                }
                event.getParentNode().filter(VariableDeclarator.class::isInstance).ifPresent(instances::add);
            }
            return;
        }
        if (current == null || current.tracking() == Tracking.DETACHED) {
            return;
        }
        boolean all = END_CONTEXT.contains(name);
        if (!all && !UNMANAGE.contains(name) && !OPTIONS.contains(name)) {
            return;
        }
        if (!all && (event.getArguments().isEmpty()
                || LocalTypes.aliasRoot(event.getArgument(0)).filter(instances::contains).isEmpty())) {
            return;
        }
        boolean conditional = Evidence.before(change, event)
                ? Branches.isGuardedOnNormalPath(event, load.findAncestor(MethodDeclaration.class).orElseThrow())
                : Branches.isConditionalBefore(event, change);
        if (conditional) {
            current = Outcome.unknown();
            return;
        }
        if (all || UNMANAGE.contains(name)) {
            if (Evidence.before(event, load)) {
                current = null;
                instances.clear();
            } else if (Evidence.before(event, change) && !name.equals("remove") && !name.equals("delete")) {
                current = new Outcome(Tracking.DETACHED, event);
            } else {
                // Отсоединение после изменения разбирают правила потери несохранённых значений.
                current = Outcome.unknown();
            }
        } else if (name.equals("refresh") && Evidence.before(change, event)) {
            current = Outcome.unknown();
        } else if (name.equals("setReadOnly") && event.getArguments().size() == 2) {
            Outcome next = mode(event, change);
            if (Evidence.before(change, event) && lost == null) {
                // При возврате в режим записи Hibernate принимает текущее значение за исходное.
                if (current.tracking() == Tracking.READ_ONLY) {
                    lost = current;
                } else if (next.tracking() == Tracking.READ_ONLY) {
                    lost = next;
                }
            }
            current = next;
        }
    }

    private static Outcome mode(MethodCallExpr event, Node site) {
        if (Evidence.before(event, site) && Branches.isConditionalBefore(event, site)) {
            return Outcome.unknown();
        }
        Expression flag = event.getArgument(event.getArguments().size() - 1);
        return ConstantValues.condition(flag)
                .map(enabled -> enabled ? new Outcome(Tracking.READ_ONLY, event) : Outcome.managed())
                .orElseGet(Outcome::unknown);
    }

    private boolean sameKey(MethodCallExpr other) {
        if (!other.getArgument(0).equals(load.getArgument(0))) {
            return false;
        }
        Expression key = load.getArgument(1);
        Expression candidate = other.getArgument(1);
        return ConstantValues.evaluate(key)
                .flatMap(value -> ConstantValues.evaluate(candidate).map(actual -> ConstantValues.same(value, actual)))
                .orElseGet(() -> key.isNameExpr() && Evidence.same(key, candidate)
                        && LocalTypes.findDeclaration(key).filter(variable -> !ConstantValues.isReassigned(variable)).isPresent());
    }
}
