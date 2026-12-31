package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.performance.ConversionKinds.PARSERS;
import static ru.akvine.zond.rules.performance.ConversionKinds.label;
import static ru.akvine.zond.rules.performance.ConversionKinds.owner;

/** Учитывает операции с известной стоимостью. Произвольные геттеры сами по себе не считаются дорогими. */
public final class SortKeyWork {
    private static final Set<String> TEXT = Set.of("split", "replaceAll", "replaceFirst", "matches",
            "toLowerCase", "toUpperCase", "getBytes");
    private static final Set<String> REDUCTIONS = Set.of("sum", "min", "max", "average", "collect", "toList",
            "reduce", "toArray", "summaryStatistics", "anyMatch", "noneMatch", "allMatch");
    private static final int MAX_HELPERS = 2;
    private static final int MAX_VISITS = 32;
    private final List<SourceFile> sources;
    private final TextTransforms transforms;
    private CallGraph graph;

    public static final class Search {
        private final Set<Node> invariant;
        private int remaining = MAX_VISITS;

        public Search(Set<Node> invariant) {
            this.invariant = invariant;
        }

        public boolean skip(Expression operation) {
            return invariant.contains(operation);
        }

        public boolean available() {
            return remaining > 0;
        }

        public boolean take() {
            if (!available()) {
                return false;
            }
            remaining--;
            return true;
        }
    }

    public SortKeyWork(List<SourceFile> sources, int targetJava) {
        this.sources = sources;
        transforms = TextTransforms.of(sources, targetJava);
    }

    public String cost(SourceFile source, Expression function) {
        if (function instanceof LambdaExpr lambda) {
            return cost(lambda.getBody(), 0, new Search(transforms.analysis(source).covered()));
        }
        if (!(function instanceof MethodReferenceExpr reference)) {
            return null;
        }
        if (reference.getScope().isTypeExpr()) {
            Type type = reference.getScope().asTypeExpr().getType();
            String name = reference.getIdentifier();
            String owner = owner(LocalTypes.typeName(type), name);
            if (owner != null && LibraryTypes.compatible(type, owner)) {
                return label(owner, name);
            }
            if (TEXT.contains(name) && LibraryTypes.compatible(type, "java.lang.String")) {
                return "String." + name;
            }
        }
        List<MethodDeclaration> targets = MethodReferences.targets(reference, ProjectClasses.of(sources));
        return helper(targets, 0, new Search(Set.of()));
    }

    public String cost(Node body, int depth, Search search) {
        for (ObjectCreationExpr creation : body.findAll(ObjectCreationExpr.class)) {
            if (search.skip(creation) || Nodes.isInNestedScope(creation, body)) {
                continue;
            }
            String owner = owner(creation.getType().getNameAsString(), "new");
            if (owner != null && LibraryTypes.compatible(creation.getType(), owner)) {
                return label(owner, "new");
            }
        }
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (search.skip(call) || call != body && Nodes.isInNestedScope(call, body)) {
                continue;
            }
            String work = operation(call);
            if (work != null) {
                return work;
            }
            if (depth < MAX_HELPERS && search.take()) {
                String delegated = helper(targets(call), depth, search);
                if (delegated != null) {
                    return delegated;
                }
            }
        }
        return null;
    }

    public String helper(List<MethodDeclaration> targets, int depth, Search search) {
        if (targets.size() != 1 || depth >= MAX_HELPERS || !search.available()) {
            return null;
        }
        MethodDeclaration method = targets.getFirst();
        return method.getBody().map(body -> cost(body, depth + 1, search)).orElse(null);
    }

    public List<MethodDeclaration> targets(MethodCallExpr call) {
        if (graph == null) {
            graph = CallGraph.of(sources);
        }
        return graph.targetsOf(call);
    }

    public String operation(MethodCallExpr call) {
        String name = call.getNameAsString();
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver != null) {
            String type = receiver.isNameExpr() ? receiver.asNameExpr().getNameAsString()
                    : receiver.isFieldAccessExpr() ? receiver.asFieldAccessExpr().getNameAsString() : "";
            String owner = owner(type, name);
            if (owner != null && LibrarySymbols.on(call, owner)) {
                if (!name.equals("valueOf") || call.getArguments().size() == 1 && text(call.getArgument(0))) {
                    return label(owner, name);
                }
            }
            if (TEXT.contains(name) && text(receiver)) {
                return "String." + name;
            }
            if (REDUCTIONS.contains(name) && IterationBounds.isStream(receiver)
                    && !IterationBounds.isSmallSource(receiver)) {
                return "Stream." + name;
            }
        } else if (PARSERS.containsKey(name) && LibrarySymbols.on(call, "java.lang." + PARSERS.get(name))) {
            return PARSERS.get(name) + "." + name;
        }
        return null;
    }

    public boolean text(Expression value) {
        if (StringGrowth.text(value)) {
            return true;
        }
        if (value instanceof MethodCallExpr call) {
            List<MethodDeclaration> methods = targets(call);
            return methods.size() == 1 && LibraryTypes.compatible(methods.getFirst().getType(), "java.lang.String");
        }
        return LocalTypes.typeOf(value).filter("String"::equals).isPresent()
                && LibraryTypes.compatible(value, "String", "java.lang.String");
    }
}
