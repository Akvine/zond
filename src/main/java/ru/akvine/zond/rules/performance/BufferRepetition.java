package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;

/** Проверяет фактический буфер у вызывающего кода и флаги, разрешающие изменение внутри помощника. */
public final class BufferRepetition {
    private final List<SourceFile> sources;
    private final MembershipSources inputs;

    public BufferRepetition(List<SourceFile> sources, MembershipSources inputs) {
        this.sources = sources;
        this.inputs = inputs;
    }

    public Repeated find(BufferEdit edit) {
        MethodCallExpr call = edit.call();
        if (TestClasses.isInside(call) || LazyPipeline.insideDormantCallback(call)
                || ConstantValues.isUnreachable(call, null)) {
            return null;
        }
        Origin origin = inputs.expression(edit.receiver(), MembershipSources.Access.BUFFER, call, 0);
        return inputs.repeated(call, origin, repeat -> active(edit, repeat));
    }

    public boolean active(BufferEdit edit, Repeated repeat) {
        List<Expression> path = repeat.path();
        Expression entry = path.isEmpty() ? edit.call() : path.getFirst();
        if (IterationUse.of(entry) == IterationUse.ONCE) {
            return false;
        }
        Node scope = repeat.loop();
        if (!Nodes.isInside(entry, scope)) {
            scope = entry.findAncestor(LambdaExpr.class).map(Node.class::cast).orElse(scope);
        }
        if (edit.measuredEnd() != null && (!path.isEmpty() || Nodes.isInside(edit.measuredEnd(), scope))) {
            return false;
        }
        if (!path.isEmpty() && !reachable(path, edit)) {
            return false;
        }
        AccumulatorLoop loop = new AccumulatorLoop(scope, repeat.origin().declaration());
        return loop.keepsValue(entry) && !loop.hasSizeLimit(entry) && BufferOrder.growing(loop, edit, entry);
    }

    public boolean reachable(List<Expression> path, BufferEdit edit) {
        ArgumentFacts facts = new ArgumentFacts();
        Node owner = null;
        CallGraph graph = CallGraph.of(sources);
        for (Expression hop : path) {
            if (!(hop instanceof MethodCallExpr call) || !facts.reachable(hop, owner)) {
                return false;
            }
            List<MethodDeclaration> targets = graph.targetsOf(call);
            if (targets.size() != 1) {
                return false;
            }
            owner = targets.getFirst();
            facts = facts.invoke(call, targets.getFirst());
        }
        Node parameter = LocalTypes.findDeclaration(edit.receiver()).orElse(null);
        if (owner == null || parameter == null || !facts.reachable(edit.call(), owner)) {
            return false;
        }
        AccumulatorLoop method = new AccumulatorLoop(owner, parameter);
        return !method.hasSizeLimit(edit.call()) && !BufferOrder.cleared(method, edit, edit.call());
    }
}
