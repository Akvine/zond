package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;

/** Не запускаем обход графа вызовов для каждого size(), если в проекте нет таких очередей. */
public final class QueueSizes {
    private final MembershipSources inputs;

    public QueueSizes(List<SourceFile> sources, int targetJava) {
        this.inputs = MembershipSources.present(sources, MembershipSources.Access.SIZE)
                ? new MembershipSources(sources, targetJava) : null;
    }

    public boolean present() {
        return inputs != null;
    }

    public MembershipSources inputs() {
        return inputs;
    }

    public MembershipSources.Repeated repeated(MethodCallExpr call) {
        if (inputs == null || !call.getNameAsString().equals("size") || !call.getArguments().isEmpty()
                || call.getScope().isEmpty() || TestClasses.isInside(call) || LazyPipeline.insideDormantCallback(call)) {
            return null;
        }
        MembershipSources.Origin queue = inputs.expression(call.getScope().orElseThrow(), MembershipSources.Access.SIZE, call, 0);
        return inputs.repeated(call, queue);
    }
}
