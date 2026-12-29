package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Режим TransactionTemplate в точке execute, включая вложенные обратные вызовы. */
public final class TransactionTemplates {
    public enum Propagation {
        ACTIVE, SUPPORTS, SUSPENDED, UNKNOWN
    }

    private static final Set<String> SETTERS = Set.of("setPropagationBehavior", "setPropagationBehaviorName");
    private static final int MAX_NESTING = 12;
    private static final TransactionTemplates EMPTY = new TransactionTemplates(new IdentityHashMap<>());
    private final Map<MethodCallExpr, Propagation> callbacks;

    private TransactionTemplates(Map<MethodCallExpr, Propagation> callbacks) {
        this.callbacks = callbacks;
    }

    public static TransactionTemplates empty() {
        return EMPTY;
    }

    public static TransactionTemplates inspect(Node method, List<Node> sites) {
        Optional<MethodCallExpr> outer = TransactionScopes.enclosingCallback(method);
        List<MethodCallExpr> callbacks = new ArrayList<>();
        outer.ifPresent(callbacks::add);
        List<MethodCallExpr> settings = new ArrayList<>();
        if (outer.isPresent()) {
            Nodes.enclosingCallable(outer.get()).ifPresent(owner ->
                    settings.addAll(owner.findAll(MethodCallExpr.class, TransactionTemplates::setter)));
        }
        for (Node node : sites) {
            if (node instanceof MethodCallExpr call) {
                if (TransactionScopes.isCallback(call)) {
                    callbacks.add(call);
                }
                if (setter(call)) {
                    settings.add(call);
                }
            }
        }
        if (callbacks.isEmpty()) {
            return EMPTY;
        }
        TransactionSettings configuration = new TransactionSettings(settings);
        Map<MethodCallExpr, Propagation> modes = new IdentityHashMap<>();
        for (MethodCallExpr callback : callbacks) {
            modes.put(callback, configuration.at(callback));
        }
        return new TransactionTemplates(modes);
    }

    public boolean hasCallbacks() {
        return !callbacks.isEmpty();
    }

    public Optional<Propagation> at(Node site, boolean activeOnEntry) {
        if (!hasCallbacks()) {
            return Optional.empty();
        }
        Node current = site;
        for (int i = 0; i < MAX_NESTING; i++) {
            MethodCallExpr callback = TransactionScopes.enclosingCallback(current).orElse(null);
            if (callback == null) {
                if (current == site) {
                    return Optional.empty();
                }
                return Optional.of(activeOnEntry && !CodeContexts.isDeferred(current)
                        ? Propagation.ACTIVE : Propagation.SUPPORTS);
            }
            if (CodeContexts.isDeferred(current, callback)) {
                return Optional.of(Propagation.SUSPENDED);
            }
            Propagation mode = callbacks.getOrDefault(callback, Propagation.ACTIVE);
            if (mode != Propagation.SUPPORTS) {
                return Optional.of(mode);
            }
            current = callback;
        }
        return Optional.of(Propagation.UNKNOWN);
    }

    public static boolean setter(MethodCallExpr call) {
        return SETTERS.contains(call.getNameAsString()) && call.getScope().isPresent()
                && call.getArguments().size() == 1 && !CodeContexts.isDeferred(call);
    }
}
