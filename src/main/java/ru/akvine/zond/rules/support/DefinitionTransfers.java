package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.LabeledStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.YieldStmt;
import ru.akvine.zond.rules.support.ReachingDefinitions.State;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Передаёт состояние к месту продолжения break, continue и yield.
 * Если переход покидает try, сначала его обрабатывает ближайший finally.
 */
public final class DefinitionTransfers {
    private final Deque<Scope> scopes = new ArrayDeque<>();

    public void enter(Node owner) {
        scopes.push(new Scope(owner));
    }

    public Scope leave() {
        return scopes.pop();
    }

    public void transfer(Statement jump, State state) {
        for (Scope scope : scopes) {
            if (scope.owner instanceof LambdaExpr) {
                return;
            }
            if (scope.owner instanceof TryStmt) {
                scope.pending.add(new Pending(jump, state.copy()));
                return;
            }
            if (scope.accepts(jump)) {
                if (jump instanceof ContinueStmt) {
                    scope.continues.add(state.copy());
                } else {
                    scope.exits.add(state.copy());
                }
                return;
            }
        }
    }

    public record Pending(Statement jump, State state) {
    }

    public static final class Scope {
        private final Node owner;
        private final List<State> exits = new ArrayList<>();
        private final List<State> continues = new ArrayList<>();
        private final List<Pending> pending = new ArrayList<>();

        private Scope(Node owner) {
            this.owner = owner;
        }

        public List<State> exits() {
            return exits;
        }

        public List<State> continues() {
            return continues;
        }

        public List<Pending> pending() {
            return pending;
        }

        private boolean accepts(Statement jump) {
            if (jump instanceof YieldStmt) {
                return owner instanceof SwitchExpr;
            }
            if (jump instanceof BreakStmt stop) {
                if (stop.getLabel().isPresent()) {
                    return owner instanceof LabeledStmt target
                            && target.getLabel().asString().equals(stop.getLabel().get().asString());
                }
                return Nodes.isLoop(owner) || owner instanceof SwitchStmt;
            }
            if (jump instanceof ContinueStmt next && Nodes.isLoop(owner)) {
                return next.getLabel().isEmpty()
                        || owner.getParentNode().orElse(null) instanceof LabeledStmt target
                        && target.getLabel().asString().equals(next.getLabel().get().asString());
            }
            return false;
        }
    }
}
