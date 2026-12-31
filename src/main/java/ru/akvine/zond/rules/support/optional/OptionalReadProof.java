package ru.akvine.zond.rules.support.optional;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallerGuards;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalFailures;
import ru.akvine.zond.rules.support.OptionalPresence;

import java.util.ArrayList;
import java.util.List;

/** Для снятия предупреждения доказательство должно выполняться для каждого допустимого вызова. */
public final class OptionalReadProof {
    private final SourceFile file;
    private final OptionalPresence presence;
    private CallerGuards guards;

    public OptionalReadProof(SourceFile file, OptionalPresence presence) {
        this.file = file;
        this.presence = presence;
    }

    public record Proof(boolean safe, List<FindingEvidence.Origin> failures) {
        public static final Proof SAFE = new Proof(true, List.of());
        public static final Proof UNKNOWN = new Proof(false, List.of());

        public Proof {
            failures = List.copyOf(failures);
        }
    }

    public Proof assess(MethodCallExpr access, Expression receiver) {
        if (ConstantValues.isUnreachable(access, file.unit())
                || new OptionalResults(presence).present(receiver, new CallFrame(access))) {
            return Proof.SAFE;
        }
        return new Traversal(receiver, access).verify(access, null, 0);
    }

    public record Edge(MethodCallExpr call, MethodDeclaration target, Edge next, boolean deferred) {
    }

    public final class Traversal {
        private final Expression receiver;
        private final MethodCallExpr access;
        private int remaining = CallerGuards.MAX_SITES;

        public Traversal(Expression receiver, MethodCallExpr access) {
            this.receiver = receiver;
            this.access = access;
        }

        public Proof verify(MethodCallExpr usage, Edge next, int depth) {
            if (depth >= CallerGuards.MAX_DEPTH || remaining <= 0
                    || !(Nodes.enclosingCallable(usage).orElse(null) instanceof MethodDeclaration target)
                    || !target.isPrivate()) {
                return Proof.UNKNOWN;
            }
            if (guards == null) {
                guards = new CallerGuards(List.of(file));
            }
            List<CallGraph.Invocation> callers = guards.callsTo(target);
            if (callers.isEmpty() || callers.size() > remaining) {
                return Proof.UNKNOWN;
            }
            remaining -= callers.size();
            boolean deferred = Nodes.isInNestedScope(usage, target) || next != null && next.deferred();
            List<FindingEvidence.Origin> failures = new ArrayList<>();
            for (CallGraph.Invocation incoming : callers) {
                MethodCallExpr call = incoming.site();
                Edge edge = new Edge(call, target, next, deferred);
                OptionalResults.State state = stateAt(edge);
                if (state == OptionalResults.State.PRESENT) {
                    continue;
                }
                Proof outer = verify(call, edge, depth + 1);
                if (outer.safe()) {
                    continue;
                }
                if (!deferred && state == OptionalResults.State.EMPTY
                        && call.findCompilationUnit().orElse(null) == file.unit()) {
                    failures.add(FindingEvidence.Origin.at(file.path(), call));
                } else if (!outer.failures().isEmpty()) {
                    failures.addAll(outer.failures());
                } else {
                    return Proof.UNKNOWN;
                }
            }
            return failures.isEmpty() ? Proof.SAFE : new Proof(false, failures);
        }

        public OptionalResults.State stateAt(Edge start) {
            CallFrame frame = new CallFrame(start.call());
            for (Edge edge = start; edge != null; edge = edge.next()) {
                MethodCallExpr call = edge.call();
                Node boundary = Nodes.enclosingCallable(call).orElse(file.unit());
                // Аргумент сохраняется в замыкании. Внешний catch к моменту чтения может уже завершиться.
                if (!edge.deferred() && OptionalFailures.handled(call) || !frame.facts().reachable(call, boundary)) {
                    return OptionalResults.State.PRESENT;
                }
                frame = frame.enter(call, edge.target());
            }
            return frame.facts().reachable(access, frame.method())
                    ? new OptionalResults(presence).resolve(receiver, frame, 0).state() : OptionalResults.State.PRESENT;
        }
    }
}
