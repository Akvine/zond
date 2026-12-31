package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Project;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Relation;
import ru.akvine.zond.rules.performance.RelationElements.Element;
import ru.akvine.zond.rules.performance.RelationReaders.Read;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.RepositoryFetch;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Сопоставляет прочитанные конвертером пути с планом именно той выборки, которая обрабатывается в цикле. */
public final class RelationAnalysis {
    private final Project project;
    private final RelationElements elements;
    private final RelationReaders readers;
    private final RelationUse use;
    private final RelationPaths paths;
    private final RelationGraphs graphs;
    private final RelationCardinality cardinality;
    private final Set<String> getters = new HashSet<>();
    private final Map<MethodCallExpr, Optional<Set<String>>> fetches = new IdentityHashMap<>();

    public record Access(Relation relation, Expression getter, MethodCallExpr loading, String path,
                         boolean filtered, boolean inverse, String prerequisite) {
    }

    public RelationAnalysis(ScanContext context, Project project, int targetJava) {
        this.project = project;
        paths = new RelationPaths(project.classes());
        elements = new RelationElements(project, targetJava, paths);
        cardinality = new RelationCardinality(context, project.classes());
        graphs = new RelationGraphs(project.classes());
        use = new RelationUse(project.graph(), project.classes(), SpringConditions.of(context), targetJava);
        readers = new RelationReaders(context.sources(), project, use, paths);
        project.lazy().values().forEach(fields -> getters.addAll(fields.keySet()));
    }

    public List<Access> reads(Expression site) {
        boolean direct = site instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && call.getScope().isPresent() && getters.contains(call.getNameAsString());
        boolean reference = site instanceof MethodReferenceExpr method && getters.contains(method.getIdentifier());
        boolean converted = readers.candidate(site);
        if (!(direct || reference || converted) || !elements.repeated(site)
                || TestClasses.isInside(site) || !RelationUse.active(site)) {
            return List.of();
        }
        List<Access> result = new ArrayList<>();
        Element input = site instanceof MethodReferenceExpr method ? elements.reference(method) : null;
        if (direct && site instanceof MethodCallExpr call) {
            Element row = elements.of(call.getScope().orElseThrow(), site);
            if (row != null) {
                direct(result, site, row, call.getNameAsString());
            }
        }
        if (reference && input != null && site instanceof MethodReferenceExpr method
                && method.getParentNode().orElse(null) instanceof MethodCallExpr) {
            String type = input.entity() == null ? MethodReferences.scopeType(method).orElse(null) : input.entity();
            direct(result, site, new Element(input.source(), type, input.path()), method.getIdentifier());
        }
        if (converted) {
            for (Read read : readers.reads(site, input == null ? null : input.entity())) {
                Element element = argument(site, read, input);
                if (element != null) {
                    add(result, site, read.relation(), read.getter(),
                            new Element(element.source(), element.entity(), element.path() + read.prefix()));
                }
            }
        }
        return result;
    }

    public Element argument(Expression site, Read read, Element input) {
        if (site instanceof MethodReferenceExpr) {
            return read.parameter() == 0 ? input : null;
        }
        if (site instanceof NodeWithArguments<?> call && read.parameter() < call.getArguments().size()) {
            return elements.of(call.getArgument(read.parameter()), site);
        }
        return null;
    }

    public void direct(List<Access> result, Expression site, Element element, String getter) {
        Map<String, String> fields = project.lazy().get(element.entity());
        if (fields != null && fields.containsKey(getter)) {
            String field = fields.get(getter);
            String linked = paths.target(element.entity(), field);
            if (site instanceof MethodCallExpr call && use.loaded(call, linked)
                    || site instanceof MethodReferenceExpr && site.getParentNode().orElse(null) instanceof MethodCallExpr operation
                    && use.pipeline(operation, 6, linked)) {
                add(result, site, new Relation(element.entity(), field), site, element);
            }
        }
    }

    public void add(List<Access> result, Expression site, Relation relation, Expression getter, Element element) {
        String path = element.path() + relation.field();
        RelationElements.Selection selection = elements.selection(element.source());
        MethodCallExpr query = selection.query();
        String prerequisite = RelationUse.prerequisite(getter);
        boolean loaded = graphs.loaded(selection.execution(), path);
        if (query != null) {
            Optional<Set<String>> known = fetches.computeIfAbsent(query, load -> RepositoryFetch.paths(load, project.classes()));
            if (known.isEmpty()) {
                return;
            }
            loaded |= known.get().contains(path);
            if (prerequisite != null && (known.get().contains(prerequisite)
                    || graphs.loaded(selection.execution(), prerequisite))) {
                prerequisite = null;
            }
        }
        // В графе Hibernate обратная связь может замкнуть путь. Явный JOIN FETCH всё равно выполняется.
        boolean inverse = loaded && paths.inverse(relation, path);
        if (loaded && (!inverse || joined(query, path))) {
            return;
        }
        if (InsertedRelations.initialized(site, relation, project) || InsertedRelations.alreadyRead(site, relation)
                || result.stream().anyMatch(existing -> existing.relation().equals(relation) && existing.path().equals(path))) {
            return;
        }
        RelationCardinality.Bound bound = cardinality.of(query, relation, path);
        if (bound != RelationCardinality.Bound.ONE) {
            result.add(new Access(relation, getter, query, path, bound == RelationCardinality.Bound.FILTERED, inverse, prerequisite));
        }
    }

    public boolean joined(MethodCallExpr query, String path) {
        return query != null && RepositoryFetch.jpql(query, project.classes()).flatMap(RepositoryFetch::plan)
                .filter(plan -> plan.loaded().contains(path)).isPresent();
    }
}
