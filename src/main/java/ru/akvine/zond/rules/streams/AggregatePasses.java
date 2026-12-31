package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.ReadConditions;
import ru.akvine.zond.rules.performance.ReadPaths;
import ru.akvine.zond.rules.performance.ReadUse;
import ru.akvine.zond.rules.performance.ReadValue;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Подставляет аргументы вызовов и ищет два достижимых обхода одной версии данных. */
public final class AggregatePasses {
    private static final int MAX_ROUTES = 64;
    private static final int MAX_DEPTH = 4;
    private static final int MAX_PREVIOUS = 12;
    private static final int MAX_GROUP = 48;
    private final CallGraph.Invocations calls;
    private final AggregateMutations changes;
    private final Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
    private final Map<Node, List<Use>> uses = new IdentityHashMap<>();
    private final List<Node> owners = new ArrayList<>();

    public record Key(ReadValue value, List<String> selection) {
    }

    public record Use(MethodCallExpr site, AggregateOperation operation, AggregateInput input,
                      ReadConditions guard, ReadConditions before, ReadConditions after) {
        public boolean indirect() {
            return site != operation.site();
        }

        public String kind() {
            return operation.kind();
        }
    }

    public record Group(SourceFile file, List<Use> passes, Use size, boolean conditional) {
        public Group {
            passes = List.copyOf(passes);
        }

        public boolean bounded() {
            return passes.size() == MAX_GROUP;
        }
    }

    public AggregatePasses(List<SourceFile> sources, int targetJava) {
        this.calls = CallGraph.unambiguousInvocations(sources);
        this.changes = new AggregateMutations(CallGraph.of(sources), targetJava);
        for (SourceFile source : sources) {
            files.put(source.unit(), source);
        }
    }

    public void add(AggregateOperation operation) {
        MethodCallExpr site = operation.site();
        Node owner = Nodes.invocationOwner(site).orElse(null);
        if (owner == null) {
            return;
        }
        AggregateInput input = AggregateInput.resolve(operation.input(), changes.definitions(owner));
        if (input != null) {
            ReadConditions path = AggregateMutations.conditions(site, owner)
                    .and(input.original(owner, changes.definitions(owner)));
            new Search().visit(owner, new Use(site, operation, input, path, ReadConditions.ALWAYS, ReadConditions.ALWAYS), 0);
        }
    }

    public void forEach(Consumer<Group> consumer) {
        for (Node owner : owners) {
            List<Use> candidates = uses.get(owner);
            if (candidates.size() < 2) {
                continue;
            }
            SourceFile source = owner.findCompilationUnit().map(files::get).orElse(null);
            if (source != null) {
                candidates.sort(Comparator.comparing(use -> use.site().getEnd().orElseThrow()));
                inspect(source, owner, candidates, consumer);
            }
        }
    }

    public void inspect(SourceFile source, Node owner, List<Use> candidates, Consumer<Group> consumer) {
        Map<Key, List<Use>> groups = new LinkedHashMap<>();
        for (Use current : candidates) {
            Key key = current.operation().fullInput() ? new Key(current.input().backing(), List.of())
                    : new Key(current.input().key(), current.operation().selection());
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(current);
        }
        for (List<Use> group : groups.values()) {
            if (group.size() >= 2) {
                collect(source, owner, group, consumer);
            }
        }
    }

    /** Каждый последующий проход должен быть совместим с уже найденным путём и читать те же данные. */
    public void collect(SourceFile source, Node owner, List<Use> group, Consumer<Group> consumer) {
        Deque<Use> previous = new ArrayDeque<>();
        List<Use> passes = new ArrayList<>();
        ReadConditions path = ReadConditions.ALWAYS;
        Use size = null;
        for (Use current : group) {
            if (current.operation().sizeOnly()) {
                if (passes.isEmpty()) {
                    size = current;
                }
                continue;
            }
            if (!passes.isEmpty()) {
                ReadConditions longer = path.and(repeated(owner, passes.getLast(), current));
                if (longer.possible() && passes.stream().allMatch(prior ->
                        ReadPaths.sameExecution(prior.site(), current.site()))) {
                    passes.add(current);
                    path = longer;
                    if (passes.size() == MAX_GROUP) {
                        break;
                    }
                }
                continue;
            }
            for (Use first : previous) {
                ReadConditions both = repeated(owner, first, current);
                if (both.possible()) {
                    passes.add(first);
                    passes.add(current);
                    path = both;
                    break;
                }
            }
            previous.addFirst(current);
            if (previous.size() > MAX_PREVIOUS) {
                previous.removeLast();
            }
        }
        if (passes.isEmpty()) {
            return;
        }
        Use first = passes.getFirst();
        if (size != null && (!size.site().getEnd().orElseThrow().isBefore(first.site().getBegin().orElseThrow())
                || !repeated(owner, size, first).compatible(path))) {
            size = null;
        }
        consumer.accept(new Group(source, passes, size, !path.guard().isEmpty()));
    }

    public ReadConditions repeated(Node owner, Use first, Use second) {
        if (first.site() == second.site() || !ReadPaths.sameExecution(first.site(), second.site())
                || Nodes.isInside(first.site(), second.site()) || Nodes.isInside(second.site(), first.site())) {
            return ReadConditions.NEVER;
        }
        List<String> left = first.operation().selection();
        List<String> right = second.operation().selection();
        if (!left.isEmpty() && !right.isEmpty() && !left.equals(right) && !first.input().immutableRows()) {
            return ReadConditions.NEVER;
        }
        ReadConditions path = first.guard().and(first.after()).and(second.guard()).and(second.before());
        return changes.unchanged(owner, first.input(), first.site(), second.site(), path);
    }

    public final class Search {
        private int remaining = MAX_ROUTES;

        public void visit(Node owner, Use use, int depth) {
            if (!use.guard().possible()) {
                return;
            }
            uses.computeIfAbsent(owner, key -> {
                owners.add(key);
                return new ArrayList<>();
            }).add(use);
            if (!(owner instanceof MethodDeclaration method) || depth >= MAX_DEPTH || remaining <= 0
                    || ReadPaths.lambdaOf(use.site()) != null || use.operation().sizeOnly()) {
                return;
            }
            int parameter = use.input().parameter(method);
            if (parameter < 0) {
                return;
            }
            List<CallGraph.Invocation> invocations = calls.uniqueCallsTo(method);
            if (invocations.isEmpty()) {
                return;
            }
            ReadConditions before = changes.unchanged(owner, use.input(), null, use.site(), use.before());
            ReadConditions after = changes.unchanged(owner, use.input(), use.site(), null, use.after());
            for (CallGraph.Invocation invocation : invocations) {
                if (--remaining < 0) {
                    return;
                }
                MethodCallExpr site = invocation.site();
                Node caller = invocation.caller();
                if (parameter >= site.getArguments().size() || caller == owner || !ActiveInvocations.active(site)) {
                    continue;
                }
                Expression argument = site.getArgument(parameter);
                AggregateInput target = use.input().bind(argument, changes.definitions(caller));
                if (target == null || IterationBounds.isSmallSource(argument) || GuardedSize.smallSource(argument, site)) {
                    continue;
                }
                MethodDeclaration parent = caller instanceof MethodDeclaration declaration ? declaration : null;
                ReadConditions guard = AggregateMutations.conditions(site, caller)
                        .and(target.original(caller, changes.definitions(caller)))
                        .and(use.guard().bind(site, ReadUse.naming(parent)));
                Use bound = new Use(site, use.operation(), target, guard, before.bind(site, ReadUse.naming(parent)),
                        after.bind(site, ReadUse.naming(parent)));
                visit(caller, bound, depth + 1);
            }
        }
    }
}
