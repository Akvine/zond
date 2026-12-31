package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Отделяет встроенные методы Spring Data JPA от запросов приложения и пользовательских реализаций. */
public final class DeleteOperations {
    private static final Set<String> ALL = Set.of("deleteAll", "deleteAllById");
    private static final Set<String> BUILTIN = Set.of("deleteById", "deleteAllById", "deleteAllByIdInBatch");
    private static final Pattern DERIVED = Pattern.compile("^(delete|remove)(?:\\p{Upper}\\w*?)?By\\p{Upper}.*");
    private static final Set<String> NON_JPA = Set.of("MongoRepository", "ReactiveCrudRepository",
            "CassandraRepository", "ElasticsearchRepository", "R2dbcRepository", "Neo4jRepository");
    private final RepositoryCallContracts contracts;
    private final ProjectClasses classes;
    private final DeleteArguments arguments;

    public record Removal(Node site, String label, boolean entireTable, boolean ids) {
    }

    public DeleteOperations(ProjectClasses classes, DeleteArguments arguments) {
        this.classes = classes;
        this.arguments = arguments;
        this.contracts = new RepositoryCallContracts(classes);
    }

    public static boolean derived(MethodDeclaration method) {
        String name = method.getNameAsString();
        return !BUILTIN.contains(name) && DERIVED.matcher(name).matches() && method.getBody().isEmpty()
                && !method.isStatic() && Queries.find(method).isEmpty()
                && !Annotations.hasAny(method, Set.of("Procedure", "NativeQuery"));
    }

    public static boolean managed(ClassOrInterfaceDeclaration repository, ClassOrInterfaceDeclaration entity) {
        if (repository != null && (!SpringDataTypes.repository(repository) || repository.getExtendedTypes().stream()
                .anyMatch(parent -> NON_JPA.contains(parent.getNameAsString())))) {
            return false;
        }
        if (entity != null) {
            if (Annotations.hasAny(entity, Set.of("Document", "RedisHash", "Node", "UDT"))) {
                return false;
            }
            if (RelationMappings.entity(entity)) {
                return true;
            }
            if (Repositories.storeOf(List.of(entity)) != Repositories.Store.TRANSACTIONAL
                    || entity.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .anyMatch(imp -> imp.getNameAsString().startsWith("org.springframework.data.relational."))) {
                return false;
            }
        }
        return repository == null || Repositories.storeOf(List.of(repository)) == Repositories.Store.TRANSACTIONAL;
    }

    public Removal call(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!ALL.contains(name) || call.getScope().isEmpty() || call.getArguments().size() > 1
                || !RepeatedExecutions.active(call)) {
            return null;
        }
        LambdaExpr lambda = call.findAncestor(LambdaExpr.class).orElse(null);
        if (lambda != null && LazyPipeline.unconsumed(lambda, false, 12)
                && DataCallbacks.applications(lambda, 0).isEmpty()) {
            return null;
        }
        Expression scope = call.getScope().get();
        if (!Repositories.isRepositoryCall(call) && !SpringDataTypes.receiver(scope)
                || !contracts.defaultDelete(call) || LocalTypes.typeOf(scope).filter(NON_JPA::contains).isPresent()) {
            return null;
        }
        ClassOrInterfaceDeclaration repository = RepositoryEntities.repositoryOf(scope, classes).orElse(null);
        ClassOrInterfaceDeclaration entity = RepositoryEntities.entityOf(scope, classes).orElse(null);
        if (!managed(repository, entity) || !call.getArguments().isEmpty() && arguments.small(call.getArgument(0), call)) {
            return null;
        }
        boolean all = call.getArguments().isEmpty();
        return new Removal(call, Nodes.receiverLabel(scope) + "." + name + (all ? "()" : "(...)"),
                all, name.equals("deleteAllById"));
    }

    public Removal reference(MethodReferenceExpr reference) {
        String name = reference.getIdentifier();
        if (!ALL.contains(name) || !Repositories.isRepositoryReference(reference) || !RepeatedExecutions.active(reference)
                || MethodReferences.scopeType(reference).filter(NON_JPA::contains).isPresent()) {
            return null;
        }
        ClassOrInterfaceDeclaration repository = MethodReferences.ownerOf(reference, classes).orElse(null);
        if (repository != null && (!managed(repository, RepositoryEntities.entityOf(repository, classes).orElse(null))
                || MethodReferences.declarations(reference, repository).stream().anyMatch(method ->
                method.getBody().isPresent() || Queries.find(method).isPresent()))) {
            return null;
        }
        for (DataTraversal use : DataCallbacks.applications(reference, 0)) {
            MethodCallExpr call = use.operation();
            boolean direct = Evidence.named(call, "accept", "run", "apply", "call");
            if (direct && call.getArguments().size() == 1 && arguments.small(call.getArgument(0), call)) {
                continue;
            }
            if (Evidence.named(call, "ifPresent", "ifPresentOrElse")
                    && call.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof MethodCallExpr of
                    && Evidence.named(of, "of", "ofNullable") && of.getArguments().size() == 1
                    && arguments.small(of.getArgument(0), call)) {
                continue;
            }
            return new Removal(reference, Nodes.referenceLabel(reference), direct && call.getArguments().isEmpty(),
                    name.equals("deleteAllById"));
        }
        return null;
    }
}
