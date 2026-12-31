package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CriteriaPurpose;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.SpecificationEffects;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** В Specification вызов Root.fetch добавляет соединение независимо от возвращённого предиката. */
public final class SpecificationFetches extends SpecificationEffects<List<SpecificationFetches.Access>> {
    private static final String EXECUTOR = "org.springframework.data.jpa.repository.JpaSpecificationExecutor";
    private final ProjectClasses classes;
    private final CriteriaPurpose purpose;
    private final String entity;
    private int remainingHelpers = 24;

    public record Access(MethodCallExpr site, String path, boolean conditional) {
    }

    public record Use(CriteriaPurpose purpose, ClassOrInterfaceDeclaration entity, List<Access> accesses) {
    }

    public SpecificationFetches(ProjectClasses classes, CriteriaPurpose purpose, String entity) {
        this.classes = classes;
        this.purpose = purpose;
        this.entity = entity;
    }

    public static boolean applicable(MethodCallExpr site, boolean select) {
        if (site.getScope().isEmpty()) {
            return false;
        }
        int size = site.getArguments().size();
        if (site.getNameAsString().equals("findAll")) {
            return size == 2 || size == 3;
        }
        return !select && size == 1 && Evidence.named(site, "count", "exists");
    }

    public static Use inspect(MethodCallExpr site, CallGraph graph, ActiveInvocations calls, boolean select) {
        if (!applicable(site, select) || !ActiveInvocations.active(site)) {
            return null;
        }
        Expression scope = site.getScope().orElseThrow();
        ProjectClasses classes = graph.classes();
        if (!executor(scope, classes) || graph.declarationOf(site).flatMap(MethodDeclaration::getBody).isPresent()) {
            return null;
        }
        ClassOrInterfaceDeclaration entity = RepositoryEntities.entityOf(scope, classes).orElse(null);
        int pagePosition = site.getArguments().size() - 1;
        boolean paged = pagePosition != 0;
        Expression page = site.getArgument(pagePosition);
        if (paged && !PageQuery.pageable(page, graph.declarationOf(site).orElse(null), pagePosition, graph)) {
            return null;
        }
        CriteriaPurpose purpose = select ? CriteriaPurpose.SELECT : site.getNameAsString().equals("exists")
                ? CriteriaPurpose.EXISTS : CriteriaPurpose.COUNT;
        Expression spec = site.getArgument(!select && pagePosition == 2 ? 1 : 0);
        return calls.first(site, route -> {
            InvocationFrame frame = InvocationFrame.resolve(graph, site, route);
            if (frame == null || paged && !PageQuery.paged(frame.at(page), 0)) {
                return null;
            }
            SpecificationFetches fetches = new SpecificationFetches(classes, purpose,
                    entity == null ? "" : entity.getNameAsString());
            List<Access> paths = fetches.effect(frame.at(spec));
            return paths.isEmpty() ? null : new Use(purpose, entity, paths);
        });
    }

    public static boolean executor(Expression scope, ProjectClasses classes) {
        if (LibraryTypes.declared(scope).filter(type -> LibraryTypes.compatible(type, EXECUTOR)).isPresent()) {
            return true;
        }
        ClassOrInterfaceDeclaration repository = RepositoryEntities.repositoryOf(scope, classes).orElse(null);
        return repository != null && (extendsExecutor(repository)
                || ProjectDeclarations.of(repository).ancestors(repository).stream()
                .anyMatch(type -> type instanceof ClassOrInterfaceDeclaration base && extendsExecutor(base)));
    }

    public static boolean extendsExecutor(ClassOrInterfaceDeclaration type) {
        return type.getExtendedTypes().stream().anyMatch(parent -> LibraryTypes.compatible(parent, EXECUTOR));
    }

    @Override
    public List<Access> empty() {
        return List.of();
    }

    @Override
    public List<Access> unknown() {
        return List.of();
    }

    @Override
    public List<Access> compose(List<Access> first, List<Access> second) {
        if (first.isEmpty() || second.isEmpty()) {
            return first.isEmpty() ? second : first;
        }
        List<Access> all = new ArrayList<>(first);
        all.addAll(second);
        return List.copyOf(all);
    }

    @Override
    public List<Access> alternative(List<Access> first, List<Access> second) {
        return compose(first, second).stream().map(access -> new Access(access.site(), access.path(), true)).toList();
    }

    @Override
    public List<Access> apply(Node body, Parameter root, Parameter query, InvocationFrame frame) {
        return inspectBody(body, root, query, frame, 0);
    }

    public List<Access> inspectBody(Node body, Parameter root, Parameter query, InvocationFrame frame, int depth) {
        List<Access> accesses = new ArrayList<>();
        ArgumentFacts facts = purpose.facts(body, query, entity, frame);
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(call, body) || !facts.reachable(call, body)) {
                continue;
            }
            if (!call.getNameAsString().equals("fetch")) {
                if (depth < 5 && remainingHelpers > 0) {
                    List<Access> nested = delegated(call, root, query, frame, depth);
                    if (!nested.isEmpty()) {
                        accesses.addAll(CriteriaPurpose.conditional(call, body, facts) ? alternative(nested, empty()) : nested);
                    }
                }
                continue;
            }
            String path = path(call, root);
            if (path != null) {
                accesses.add(new Access(call, path, CriteriaPurpose.conditional(call, body, facts)));
            }
        }
        return List.copyOf(accesses);
    }

    public List<Access> delegated(MethodCallExpr call, Parameter root, Parameter query,
                                  InvocationFrame frame, int depth) {
        int position = positionOf(call, root);
        if (position < 0 || --remainingHelpers < 0) {
            return empty();
        }
        List<MethodDeclaration> targets = frame.graph().targetsOf(call);
        if (targets.size() != 1) {
            return empty();
        }
        MethodDeclaration helper = targets.getFirst();
        if (helper.getParameters().size() != call.getArguments().size() || helper.getBody().isEmpty()
                || helper.getParameter(position).isVarArgs()) {
            return empty();
        }
        int index = positionOf(call, query);
        Parameter criteria = index < 0 ? null : helper.getParameter(index);
        return inspectBody(helper, helper.getParameter(position), criteria, frame.enter(call, helper), depth + 1);
    }

    public static int positionOf(MethodCallExpr call, Parameter parameter) {
        if (parameter != null) {
            for (int i = 0; i < call.getArguments().size(); i++) {
                if (LocalTypes.aliasRoot(call.getArgument(i)).orElse(null) == parameter) {
                    return i;
                }
            }
        }
        return -1;
    }

    public String path(MethodCallExpr call, Parameter root) {
        Deque<String> parts = new ArrayDeque<>();
        Expression current = call;
        for (int step = 0; step < 12 && current instanceof MethodCallExpr fetch; step++) {
            if (!fetch.getNameAsString().equals("fetch") || fetch.getScope().isEmpty() || fetch.getArguments().isEmpty()) {
                return null;
            }
            String name = CriteriaFetches.attribute(fetch.getArgument(0), classes);
            if (name == null) {
                return null;
            }
            parts.addFirst(name);
            current = LocalTypes.initialExpression(fetch.getScope().get());
        }
        return LocalTypes.aliasRoot(current).orElse(null) == root ? String.join(".", parts) : null;
    }
}
