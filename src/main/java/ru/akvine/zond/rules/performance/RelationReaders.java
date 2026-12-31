package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Project;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Relation;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Индекс чтений в конвертерах. При передаче сущности дальше сохраняется номер параметра. */
public final class RelationReaders {
    private static final int MAX_DEPTH = 8;
    private static final int MAX_READS = 48;
    private final Map<Node, List<Read>> readers = new IdentityHashMap<>();
    private final Set<String> names = new HashSet<>();
    private final Project project;
    private final RelationUse use;
    private final Set<String> entities = new HashSet<>();
    private final RelationPaths paths;

    public record Read(int parameter, Relation relation, MethodCallExpr getter, String prefix) {
    }

    public record Source(int position, String entity, String prefix) {
    }

    public record Forward(CallableDeclaration<?> caller, int source, int target, String prefix) {
    }

    public record Pending(CallableDeclaration<?> method, Read read, int depth) {
    }

    public RelationReaders(List<SourceFile> sources, Project project, RelationUse use, RelationPaths paths) {
        this.project = project;
        this.use = use;
        this.paths = paths;
        project.classes().all().stream().filter(RelationMappings::entity)
                .map(ClassOrInterfaceDeclaration::getNameAsString).forEach(entities::add);
        Map<Node, List<Forward>> incoming = new IdentityHashMap<>();
        Deque<Pending> pending = new ArrayDeque<>();
        for (SourceFile source : sources) {
            for (CallableDeclaration<?> method : source.nodesOf(CallableDeclaration.class)) {
                if (method.getParameters().isEmpty() || method.getParameters().stream()
                        .noneMatch(parameter -> entities.contains(LocalTypes.typeName(parameter.getType())))
                        || TestClasses.isInside(method)) {
                    continue;
                }
                index(method, incoming, pending);
            }
        }
        while (!pending.isEmpty()) {
            Pending current = pending.removeFirst();
            if (current.depth() >= MAX_DEPTH) {
                continue;
            }
            for (Forward edge : incoming.getOrDefault(current.method(), List.of())) {
                Read read = current.read();
                if (edge.target() == read.parameter()) {
                    add(pending, edge.caller(), new Read(edge.source(), read.relation(), read.getter(),
                            edge.prefix() + read.prefix()), current.depth() + 1);
                }
            }
        }
    }

    public void index(CallableDeclaration<?> method, Map<Node, List<Forward>> incoming, Deque<Pending> pending) {
        Map<Node, Integer> positions = new IdentityHashMap<>();
        for (int i = 0; i < method.getParameters().size(); i++) {
            Parameter param = method.getParameter(i);
            if (entities.contains(LocalTypes.typeName(param.getType()))) {
                positions.put(param, i);
            }
        }
        for (Expression site : method.findAll(Expression.class)) {
            if (!(site instanceof MethodCallExpr || site instanceof ObjectCreationExpr)
                    || Nodes.invocationOwner(site).orElse(null) != method) {
                continue;
            }
            if (site instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                Source receiver = source(method, positions, call.getScope().get(), MAX_DEPTH);
                if (receiver != null) {
                    String field = project.lazy().getOrDefault(receiver.entity(), Map.of()).get(call.getNameAsString());
                    if (field != null && use.loaded(call, paths.target(receiver.entity(), field))) {
                        add(pending, method, new Read(receiver.position(), new Relation(receiver.entity(), field),
                                call, receiver.prefix()), 0);
                    }
                }
            }
            NodeWithArguments<?> invocation = (NodeWithArguments<?>) site;
            for (int i = 0; i < invocation.getArguments().size(); i++) {
                Source input = source(method, positions, invocation.getArgument(i), MAX_DEPTH);
                if (input != null && RelationUse.active(site)) {
                    for (CallableDeclaration<?> target : called(site)) {
                        if (i < target.getParameters().size()) {
                            incoming.computeIfAbsent(target, key -> new ArrayList<>()).add(
                                    new Forward(method, input.position(), i, input.prefix()));
                        }
                    }
                }
            }
        }
    }

    public Source source(CallableDeclaration<?> method, Map<Node, Integer> positions, Expression value, int budget) {
        if (budget <= 0) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(value);
        Integer position = positions.get(LocalTypes.findDeclaration(current).orElse(null));
        if (position != null) {
            return new Source(position, LocalTypes.typeName(method.getParameter(position).getType()), "");
        }
        if (!(current instanceof MethodCallExpr call) || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        String field = RelationPaths.property(call.getNameAsString());
        if (field == null) {
            return null;
        }
        Source parent = source(method, positions, call.getScope().get(), budget - 1);
        String target = parent == null ? null : paths.target(parent.entity(), field);
        return target == null ? null : new Source(parent.position(), target, parent.prefix() + field + ".");
    }

    public void add(Deque<Pending> pending, CallableDeclaration<?> method, Read read, int depth) {
        List<Read> known = readers.computeIfAbsent(method, key -> new ArrayList<>());
        if (known.size() >= MAX_READS || known.stream().anyMatch(existing ->
                existing.parameter() == read.parameter() && existing.relation().equals(read.relation())
                        && existing.prefix().equals(read.prefix()))) {
            return;
        }
        known.add(read);
        names.add(method.getNameAsString());
        pending.addLast(new Pending(method, read, depth));
    }

    public boolean candidate(Expression site) {
        if (site instanceof MethodCallExpr call) {
            return names.contains(call.getNameAsString()) && !call.getArguments().isEmpty();
        }
        if (site instanceof ObjectCreationExpr creation) {
            return names.contains(creation.getType().getNameAsString());
        }
        if (site instanceof MethodReferenceExpr reference) {
            if (reference.getIdentifier().equals("new")) {
                ClassOrInterfaceType type = MethodReferences.constructedType(reference);
                return type != null && names.contains(type.getNameAsString());
            }
            return names.contains(reference.getIdentifier());
        }
        return false;
    }

    public List<? extends CallableDeclaration<?>> called(Expression site) {
        if (site instanceof MethodCallExpr call) {
            return project.graph().targetsOf(call);
        }
        if (site instanceof ObjectCreationExpr creation) {
            ClassOrInterfaceDeclaration type = project.classes().resolve(creation.getType()).orElse(null);
            if (type != null) {
                return ConstructorSelection.choose(type.getConstructors(), creation.getArguments()).stream().toList();
            }
        }
        return List.of();
    }

    public List<? extends CallableDeclaration<?>> targets(MethodReferenceExpr reference, String entity) {
        if (!reference.getIdentifier().equals("new")) {
            return MethodReferences.targets(reference, project.classes());
        }
        ClassOrInterfaceType type = MethodReferences.constructedType(reference);
        ClassOrInterfaceDeclaration declaration = type == null ? null : project.classes().resolve(type).orElse(null);
        if (declaration == null) {
            return List.of();
        }
        List<ConstructorDeclaration> candidates = declaration.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == 1).toList();
        if (candidates.size() == 1) {
            return candidates;
        }
        return candidates.stream().filter(constructor ->
                LocalTypes.typeName(constructor.getParameter(0).getType()).equals(entity)).toList();
    }

    public List<Read> reads(Expression site, String entity) {
        List<? extends CallableDeclaration<?>> targets = site instanceof MethodReferenceExpr reference
                ? targets(reference, entity) : called(site);
        if (targets.isEmpty()) {
            return List.of();
        }
        if (targets.size() == 1) {
            return readers.getOrDefault(targets.getFirst(), List.of());
        }
        List<Read> result = new ArrayList<>();
        for (CallableDeclaration<?> target : targets) {
            result.addAll(readers.getOrDefault(target, List.of()));
        }
        return result;
    }
}
