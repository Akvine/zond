package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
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
    private static final TransactionTemplates EMPTY = new TransactionTemplates(List.of(), false);
    private final List<MethodCallExpr> settings;
    private final boolean callbacks;

    private TransactionTemplates(List<MethodCallExpr> settings, boolean callbacks) {
        this.settings = settings;
        this.callbacks = callbacks;
    }

    public static TransactionTemplates empty() {
        return EMPTY;
    }

    public static TransactionTemplates inspect(Node method, List<Node> sites) {
        Optional<MethodCallExpr> outer = TransactionScopes.enclosingCallback(method);
        boolean present = outer.isPresent();
        List<MethodCallExpr> settings = new ArrayList<>();
        if (outer.isPresent()) {
            Nodes.enclosingCallable(outer.get()).ifPresent(owner ->
                    settings.addAll(owner.findAll(MethodCallExpr.class, TransactionTemplates::setter)));
        }
        for (Node node : sites) {
            if (node instanceof MethodCallExpr call) {
                present |= TransactionScopes.isCallback(call);
                if (setter(call)) {
                    settings.add(call);
                }
            }
        }
        return present ? new TransactionTemplates(List.copyOf(settings), true) : EMPTY;
    }

    public boolean hasCallbacks() {
        return callbacks;
    }

    public Optional<Propagation> at(Node site, boolean activeOnEntry) {
        if (!callbacks) {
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
            Propagation mode = modeOf(callback);
            if (mode != Propagation.SUPPORTS) {
                return Optional.of(mode);
            }
            current = callback;
        }
        return Optional.of(Propagation.UNKNOWN);
    }

    private Propagation modeOf(MethodCallExpr callback) {
        if (settings.isEmpty() || callback.getScope().isEmpty() || callback.getBegin().isEmpty()) {
            return Propagation.ACTIVE;
        }
        Expression scope = Nodes.unwrap(callback.getScope().orElseThrow());
        Propagation mode = Propagation.ACTIVE;
        for (MethodCallExpr setter : settings) {
            if (setter.getEnd().isEmpty() || !setter.getEnd().get().isBefore(callback.getBegin().get())
                    || !sameReceiver(scope, setter.getScope().orElseThrow())
                    || Branches.areExclusive(setter, callback)) {
                continue;
            }
            Propagation value = read(setter.getArgument(0));
            mode = mode != value && Branches.isConditionalBefore(setter, callback) ? Propagation.UNKNOWN : value;
        }
        return mode;
    }

    private static boolean sameReceiver(Expression first, Expression second) {
        Node a = LocalTypes.findDeclaration(first).orElse(null);
        Node b = LocalTypes.findDeclaration(second).orElse(null);
        if (a != null || b != null) {
            return a == b;
        }
        return first.isNameExpr() && first.equals(second);
    }

    private static boolean setter(MethodCallExpr call) {
        return SETTERS.contains(call.getNameAsString()) && call.getScope().isPresent()
                && call.getArguments().size() == 1 && !CodeContexts.isDeferred(call);
    }

    private static Propagation read(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        String name = value.isStringLiteralExpr() ? value.asStringLiteralExpr().asString()
                : value.isNameExpr() ? value.asNameExpr().getNameAsString()
                : value.isFieldAccessExpr() ? value.asFieldAccessExpr().getNameAsString() : "";
        return switch (name) {
            case "PROPAGATION_NEVER", "PROPAGATION_NOT_SUPPORTED" -> Propagation.SUSPENDED;
            case "PROPAGATION_SUPPORTS" -> Propagation.SUPPORTS;
            case "PROPAGATION_REQUIRED", "PROPAGATION_REQUIRES_NEW", "PROPAGATION_NESTED",
                    "PROPAGATION_MANDATORY" -> Propagation.ACTIVE;
            default -> Propagation.UNKNOWN;
        };
    }
}
