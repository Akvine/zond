package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Project;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.RepositoryFetch;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.List;
import java.util.Set;

/** Привязывает получателя геттера к конкретному элементу и к источнику его загрузки. */
public final class RelationElements {
    private static final Set<String> VIEWS = Set.of("stream", "parallelStream", "iterator", "listIterator",
            "getContent", "toList", "toSet", "values", "filter", "peek", "sorted", "limit", "skip", "distinct",
            "parallel", "sequential", "unordered", "getResultList", "getResultStream", "list", "setParameter",
            "setFirstResult", "setMaxResults", "setHint", "setReadOnly", "setFetchSize", "setFlushMode");
    private static final int MAX_LINKS = 16;
    private final Project project;
    private final CallbackLoops loops;
    private final RelationPaths paths;

    public record Element(Expression source, String entity, String path) {
    }

    public RelationElements(Project project, int targetJava, RelationPaths paths) {
        this.paths = paths;
        this.project = project;
        loops = new CallbackLoops(targetJava);
    }

    public boolean repeated(Expression site) {
        if (site instanceof MethodReferenceExpr reference) {
            return loops.operation(reference).isPresent() && loops.mayRepeat(site);
        }
        return loops.overData(site, CodeContexts::isRepeatedOverData) && loops.mayRepeat(site) && !Loops.endsIteration(site);
    }

    public Element reference(MethodReferenceExpr reference) {
        MethodCallExpr call = loops.operation(reference).orElse(null);
        if (call == null) {
            return null;
        }
        Expression source = ElementTypes.callbackSource(call).orElseGet(() ->
                loops.traversal(reference).map(DataTraversal::input).orElse(null));
        if (source == null) {
            return null;
        }
        String inferred = ElementTypes.callbackParameter(call, 0, 1).map(LocalTypes::typeName).orElse(null);
        return projection(source, inferred, "", MAX_LINKS);
    }

    public Element of(Expression argument, Expression site) {
        return of(argument, site, null, "", MAX_LINKS);
    }

    public Element of(Expression argument, Expression site, String entity, String path, int budget) {
        if (budget <= 0) {
            return null;
        }
        Expression receiver = Nodes.unwrap(argument);
        Node declaration = LocalTypes.findDeclaration(receiver).orElse(null);
        if (declaration != null) {
            if (entity == null) {
                entity = LocalTypes.declaredType(declaration).orElse(null);
            }
            if (declaration instanceof VariableDeclarator local && local.getInitializer().isPresent()) {
                Expression initial = LocalTypes.initialExpression(receiver);
                return initial == receiver ? null : of(initial, site, entity, path, budget - 1);
            }
            if (!(declaration instanceof Parameter || declaration instanceof VariableDeclarator)) {
                return null;
            }
            Expression source = ElementTypes.collectionOf(declaration).orElse(null);
            if (declaration instanceof Parameter parameter
                    && parameter.getParentNode().orElse(null) instanceof LambdaExpr function) {
                if (!Nodes.isInside(site, function)) {
                    return null;
                }
                if (CallbackLoops.special(function)) {
                    DataTraversal traversal = loops.traversal(function).orElse(null);
                    if (traversal == null) {
                        return null;
                    }
                    source = traversal.input();
                }
            } else if (!(declaration.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop)
                    || !Nodes.isInside(site, loop.getBody())) {
                return null;
            }
            return source == null ? null : projection(source, entity, path, budget - 1);
        }
        if (receiver.isCastExpr()) {
            return of(receiver.asCastExpr().getExpression(), site, entity, path, budget - 1);
        }
        if (!(receiver instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = call.getScope().get();
        String name = call.getNameAsString();
        if (Evidence.named(call, "save", "saveAndFlush", "merge") && call.getArguments().size() == 1
                && (SpringDataTypes.receiver(scope) || LocalTypes.typeOf(scope)
                .filter(Set.of("EntityManager", "Session")::contains).isPresent())) {
            Expression value = call.getArgument(0);
            Element input = of(value, site, entity, path, budget - 1);
            if (input != null) {
                return input;
            }
            Expression initial = LocalTypes.initialExpression(value);
            if (initial != value || value.isObjectCreationExpr() || value.isMethodCallExpr()) {
                Node iteration = Loops.enclosingIteration(site).orElse(null);
                if (iteration != null && Nodes.isInside(initial, iteration)) {
                    String type = entity == null ? LocalTypes.typeOf(value).orElse(null) : entity;
                    return new Element(call, type, path);
                }
            }
            return null;
        }
        if (name.equals("get") && call.getArguments().size() == 1) {
            Node loop = Loops.enclosingIteration(site).orElse(null);
            IterationIndex counter = IterationIndex.of(loop);
            if (counter == null || !counter.usesCounter(call.getArgument(0))) {
                return null;
            }
            return new Element(scope, entity == null ? elementType(scope) : entity, path);
        }
        if (name.equals("next") && call.getArguments().isEmpty()) {
            Expression initial = LocalTypes.initialExpression(scope);
            if (initial instanceof MethodCallExpr iterator && Evidence.named(iterator, "iterator", "listIterator")
                    && iterator.getScope().isPresent() && Loops.enclosingIteration(site)
                    .filter(loop -> !Nodes.isInside(iterator, loop)).isPresent()) {
                Expression source = iterator.getScope().get();
                return new Element(source, entity == null ? elementType(source) : entity, path);
            }
            return null;
        }
        if (name.startsWith("get") && name.length() > 3 && call.getArguments().isEmpty()) {
            Element root = of(scope, site, null, "", budget - 1);
            return advance(root, RelationPaths.property(name), entity, path);
        }
        return null;
    }

    public Element projection(Expression source, String declared, String path, int budget) {
        if (budget <= 0) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(source);
        if (current instanceof MethodCallExpr map && map.getNameAsString().equals("map")
                && map.getArguments().size() == 1 && map.getScope().isPresent()) {
            String field = mappedField(map.getArgument(0));
            if (field != null) {
                Expression previous = ElementTypes.callbackSource(map).orElse(map.getScope().get());
                return advance(projection(previous, null, "", budget - 1), field, declared, path);
            }
        }
        return new Element(source, declared != null ? declared : elementType(source), path);
    }

    public Element advance(Element input, String field, String declared, String suffix) {
        if (input == null || field == null) {
            return null;
        }
        String type = paths.target(input.entity(), field);
        if (type == null && declared == null) {
            return null;
        }
        return new Element(input.source(), type != null ? type : declared, input.path() + field + "." + suffix);
    }

    public static String mappedField(Expression mapper) {
        if (mapper instanceof MethodReferenceExpr reference) {
            return RelationPaths.property(reference.getIdentifier());
        }
        if (mapper instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getExpressionBody().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr getter
                && getter.getArguments().isEmpty()
                && getter.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == lambda.getParameter(0)) {
            return RelationPaths.property(getter.getNameAsString());
        }
        return null;
    }

    public String elementType(Expression source) {
        Type declared = ElementTypes.listElement(source).orElse(null);
        if (declared != null) {
            return LocalTypes.typeName(declared);
        }
        MethodCallExpr query = loading(source);
        if (query == null) {
            return null;
        }
        if (query.getNameAsString().equals("createQuery") && query.getArguments().size() >= 2
                && query.getArgument(1).isClassExpr()) {
            return LocalTypes.typeName(query.getArgument(1).asClassExpr().getType());
        }
        Expression receiver = query.getScope().orElse(null);
        if (receiver == null || !SpringDataTypes.receiver(receiver)) {
            return null;
        }
        ClassOrInterfaceDeclaration repository = RepositoryEntities.repositoryOf(receiver, project.classes()).orElse(null);
        if (repository != null) {
            List<MethodDeclaration> overloads = RepositoryFetch.selected(query, repository);
            if (!overloads.isEmpty()) {
                return overloads.size() == 1 ? LibraryTypes.argument(overloads.getFirst().getType(), 0)
                        .map(LocalTypes::typeName).orElse(null) : null;
            }
        }
        return Evidence.named(query, "findAll", "findAllById")
                ? RepositoryEntities.entityOf(receiver, project.classes())
                .map(ClassOrInterfaceDeclaration::getNameAsString).orElse(null) : null;
    }

    public record Selection(MethodCallExpr query, MethodCallExpr execution) {
    }

    public MethodCallExpr loading(Expression input) {
        return selection(input).query();
    }

    public Selection selection(Expression input) {
        Expression current = input;
        MethodCallExpr execution = null;
        for (int step = 0; current != null && step < MAX_LINKS; step++) {
            current = LocalTypes.initialExpression(current);
            if (current.isObjectCreationExpr() && current.asObjectCreationExpr().getArguments().size() == 1
                    && LibraryTypes.compatible(current.asObjectCreationExpr().getType(), "java.util.ArrayList")) {
                current = current.asObjectCreationExpr().getArgument(0);
                continue;
            }
            if (!(current instanceof MethodCallExpr call)) {
                break;
            }
            boolean terminal = Evidence.named(call, "getResultList", "getResultStream", "list");
            if (terminal && (!call.getArguments().isEmpty() || !DatabaseExecution.executes(call))) {
                return new Selection(call, null);
            }
            if (terminal) {
                execution = call;
            }
            if (VIEWS.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                current = call.getScope().get();
                continue;
            }
            if (call.getNameAsString().equals("copyOf") && call.getArguments().size() == 1
                    && (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set"))) {
                current = call.getArgument(0);
                continue;
            }
            List<MethodDeclaration> targets = project.graph().targetsOf(call);
            if (targets.size() == 1 && targets.getFirst().getBody().isPresent()) {
                MethodDeclaration target = targets.getFirst();
                List<ReturnStmt> returns = target.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, target));
                if (returns.size() == 1 && returns.getFirst().getExpression().isPresent()) {
                    current = returns.getFirst().getExpression().get();
                    continue;
                }
            }
            return new Selection(call, execution);
        }
        return new Selection(null, execution);
    }
}
