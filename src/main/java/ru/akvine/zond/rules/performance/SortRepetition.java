package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.MembershipSources.Access;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.streams.OrderCallbacks;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.InvocationNumbers;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** От сортировки к месту обхода и обратно с фактическими аргументами этого пути. */
public final class SortRepetition {
    private final List<SourceFile> sources;
    private final int targetJava;
    private final MembershipSources inputs;
    private final OrderCallbacks callbacks;

    public SortRepetition(List<SourceFile> sources, int targetJava, MembershipSources inputs) {
        this.sources = sources;
        this.targetJava = targetJava;
        this.inputs = inputs;
        this.callbacks = new OrderCallbacks(sources);
    }

    public record Match(Repeated execution, MethodCallExpr insertion) {
    }

    public Match find(InPlaceSort sort) {
        Access access = sort.array() ? Access.ARRAY : Access.TRAVERSAL;
        Origin origin = inputs.expression(sort.input(), access, sort.site(), 0);
        if (origin == null || sort.comparator() != null && !callbacks.safe(sort.comparator())) {
            return null;
        }
        Candidate candidate = new Candidate(sort, origin.declaration());
        inputs.repeated(sort.site(), origin, candidate::accept);
        return candidate.result;
    }

    public final class Candidate {
        private final InPlaceSort sort;
        private final Node input;
        private Match result;

        public Candidate(InPlaceSort sort, Node input) {
            this.sort = sort;
            this.input = input;
        }

        public boolean accept(Repeated repeat) {
            List<Expression> path = repeat.path();
            Expression entry = path.isEmpty() ? sort.site() : path.getFirst();
            if (IterationUse.of(entry) == IterationUse.ONCE) {
                return false;
            }
            Node loop = repeat.loop();
            if (!Nodes.isInside(entry, loop)) {
                loop = entry.findAncestor(LambdaExpr.class).map(Node.class::cast).orElse(loop);
            }
            CallGraph graph = CallGraph.of(sources);
            InvocationFrame frame = frame(graph, path, entry);
            if (frame == null || !frame.numbers().reachable(sort.site())
                    || !stable(sort.comparator(), frame, loop, 0)
                    || !nestedRange(sort, frame, loop)) {
                return false;
            }
            SortChanges changes = new SortChanges(graph, targetJava);
            Node target = input;
            Expression step = sort.site();
            while (frame.parent() != null) {
                if (!changes.accepts(frame.target(), step, target, frame.numbers())) {
                    return false;
                }
                step = frame.invocation();
                if (target instanceof Parameter parameter) {
                    Expression value = argument(parameter, frame);
                    target = value == null ? null : ArgumentWrites.binding(value);
                }
                frame = frame.parent();
                if (target == null || !frame.numbers().reachable(step)) {
                    return false;
                }
            }
            if (!changes.accepts(loop, entry, repeat.origin().declaration(), frame.numbers())) {
                return false;
            }
            result = new Match(repeat, changes.insertion());
            return true;
        }
    }

    public static InvocationFrame frame(CallGraph graph, List<Expression> path, Expression entry) {
        InvocationNumbers numbers = new InvocationNumbers(graph, Nodes.invocationOwner(entry).orElse(null));
        numbers.conditions();
        InvocationFrame frame = new InvocationFrame(graph, numbers, null, null, null);
        for (Expression hop : path) {
            if (hop instanceof MethodCallExpr call) {
                List<MethodDeclaration> targets = graph.targetsOf(call);
                if (targets.size() != 1) {
                    return null;
                }
                frame = frame.enter(call, targets.getFirst());
            }
        }
        return frame;
    }

    public static Expression argument(Parameter parameter, InvocationFrame frame) {
        if (frame.target() == null || parameter.getParentNode().orElse(null) != frame.target()) {
            return null;
        }
        int index = frame.target().getParameters().indexOf(parameter);
        return index >= 0 && index < frame.invocation().getArguments().size()
                ? frame.invocation().getArgument(index) : null;
    }

    /** Следующий поддиапазон уже отсортирован, если обе его границы сдвигаются только внутрь. */
    public boolean nestedRange(InPlaceSort sort, InvocationFrame frame, Node loop) {
        if (sort.from() == null) {
            return true;
        }
        boolean left = stable(sort.from(), frame, loop, 0);
        boolean right = stable(sort.to(), frame, loop, 0);
        if (left && right) {
            return true;
        }
        IterationIndex index = IterationIndex.of(loop);
        if (index == null || index.partial() || frame.target() != null) {
            return false;
        }
        return index.ascending() ? right && index.usesCounter(Nodes.unwrap(sort.from()))
                : left && index.usesCounter(Nodes.unwrap(sort.to()));
    }

    /** Переменный ключ сравнения и скользящее окно нельзя вынести из цикла. */
    public boolean stable(Expression input, InvocationFrame frame, Node loop, int depth) {
        if (input == null || ConstantValues.evaluate(input).isPresent()) {
            return true;
        }
        if (depth >= 12) {
            return false;
        }
        for (NameExpr use : input.findAll(NameExpr.class)) {
            Node binding = LocalTypes.findDeclaration(use).orElse(null);
            if (binding == null || Nodes.isInside(binding, input)) {
                continue;
            }
            if (binding instanceof Parameter parameter && frame.target() != null) {
                Expression source = argument(parameter, frame);
                if (source != null && (!callbacks.safe(source) || !stable(source, frame.parent(), loop, depth + 1))) {
                    return false;
                }
            } else if (Nodes.isInside(binding, loop)
                    || frame.target() != null && Nodes.isInside(binding, frame.target())) {
                if (!(binding instanceof VariableDeclarator local) || ConstantValues.isReassigned(binding)
                        || local.getInitializer().isEmpty()
                        || !stable(local.getInitializer().get(), frame, loop, depth + 1)) {
                    return false;
                }
            } else if (ConstantValues.isReassigned(binding)) {
                return false;
            }
        }
        return true;
    }
}
