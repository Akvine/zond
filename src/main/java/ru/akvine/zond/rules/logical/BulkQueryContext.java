package ru.akvine.zond.rules.logical;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithType;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

/** Проверка одного массового запроса. Для каждого вызова ищем загрузку сущностей до изменения строк. */
public final class BulkQueryContext {
    public enum Evidence {
        CLEAN,
        UNKNOWN,
        LOADED
    }

    // До обработчика события бывает несколько обёрток. Общий бюджет ограничивает и ширину графа.
    private static final int MAX_CALLERS = 12;
    private static final int MAX_HELPER_DEPTH = 3;
    private static final int MAX_METHODS = 128;
    private static final Pattern LOADING = Pattern.compile("(find|get|read|query|search|load|fetch|select|save|stream)\\w*");
    private static final Set<String> TO_ONE = Set.of("OneToOne", "ManyToOne");
    private static final Set<String> CONTEXTS = Set.of("EntityManager", "Session");

    private final MethodDeclaration query;
    private final CallGraph graph;
    private final ProjectClasses classes;
    private final ClassOrInterfaceDeclaration repository;
    private final Optional<ClassOrInterfaceDeclaration> entity;
    private int remainingMethods = MAX_METHODS;

    public BulkQueryContext(MethodDeclaration query, CallGraph graph, ProjectClasses classes) {
        this.query = query;
        this.graph = graph;
        this.classes = classes;
        this.repository = query.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        this.entity = queryEntity().or(() -> Optional.ofNullable(repository)
                .flatMap(type -> RepositoryEntities.entityOf(type, classes)));
    }

    // В JPQL целевой класс может отличаться от параметра типа JpaRepository.
    public Optional<ClassOrInterfaceDeclaration> queryEntity() {
        return Queries.find(query).filter(annotation -> !Queries.isNative(annotation))
                .flatMap(Queries::text)
                .flatMap(text -> {
                    SqlTokens sql = SqlTokens.parse(text);
                    int command = sql.command();
                    if (!sql.is(command, "update") && !sql.is(command, "delete")) {
                        return Optional.empty();
                    }
                    int start = sql.is(command + 1, "from") ? command + 2 : command + 1;
                    int last = sql.qualifiedNameEnd(start);
                    if (!sql.identifier(last)) {
                        return Optional.empty();
                    }
                    SqlTokens.Token token = sql.tokens().get(last);
                    return classes.find(text.substring(token.start(), token.end()))
                            .filter(type -> Annotations.has(type, "Entity"));
                });
    }

    public Evidence inspect() {
        List<CallGraph.Call> calls = graph.callsTo(query).stream()
                .filter(call -> !TestClasses.isInside(call.site()))
                .toList();
        if (calls.isEmpty()) {
            return Evidence.UNKNOWN;
        }
        if (requiresNew(query)) {
            return Evidence.CLEAN;
        }
        return inspect(calls, TransactionScopes.isTransactional(query), 0);
    }

    public Evidence inspect(List<CallGraph.Call> calls, boolean transactionKnown, int depth) {
        if (depth > MAX_CALLERS || remainingMethods <= 0) {
            return Evidence.UNKNOWN;
        }
        Evidence result = Evidence.CLEAN;
        for (CallGraph.Call call : calls) {
            if (--remainingMethods < 0) {
                return Evidence.UNKNOWN;
            }
            if (depth == 0 && clearsContext(call.site())) {
                continue;
            }
            MethodDeclaration caller = call.caller();
            boolean shared = TransactionScopes.isInTransaction(call.site(), graph);
            List<CallGraph.Call> parents = graph.callsTo(caller);
            // У задания без общей транзакции выборка и следующий вызов репозитория имеют разные контексты.
            if (!shared && transactionKnown && parents.isEmpty() && Annotations.has(caller, "Scheduled")) {
                continue;
            }
            Set<Node> removed = depth == 0 && entity.isPresent()
                    ? new AggregateRemoval(classes, this).consumed(query, entity.get(), caller, call.site()) : Set.of();
            if ((depth == 0 || shared) && loadsBefore(caller, call.site().getBegin(), MAX_HELPER_DEPTH, removed)) {
                return Evidence.LOADED;
            }
            if (requiresNew(caller) && parents.stream()
                    .allMatch(parent -> TransactionScopes.throughProxy(parent.site(), caller))) {
                continue;
            }
            boolean known = transactionKnown || shared;
            if (parents.isEmpty()) {
                if (!known) {
                    result = Evidence.UNKNOWN;
                }
                continue;
            }
            Evidence outer = inspect(parents, known, depth + 1);
            if (outer == Evidence.LOADED) {
                return outer;
            }
            if (outer == Evidence.UNKNOWN) {
                result = outer;
            }
        }
        return remainingMethods <= 0 ? Evidence.UNKNOWN : result;
    }

    // Явная очистка непосредственно до или после запроса заменяет clearAutomatically.
    public boolean clearsContext(MethodCallExpr site) {
        if (!(site.getParentNode().orElse(null) instanceof ExpressionStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        List<Statement> statements = block.getStatements();
        for (int i = 0; i < statements.size(); i++) {
            if (statements.get(i) == statement) {
                return i > 0 && isClear(statements.get(i - 1))
                        || i + 1 < statements.size() && isClear(statements.get(i + 1));
            }
        }
        return false;
    }

    public boolean isClear(Statement statement) {
        return statement instanceof ExpressionStmt expression
                && expression.getExpression() instanceof MethodCallExpr call
                && call.getNameAsString().equals("clear") && call.getArguments().isEmpty()
                && call.getScope().flatMap(LocalTypes::typeOf).filter(CONTEXTS::contains).isPresent();
    }

    public boolean requiresNew(MethodDeclaration method) {
        return TransactionalAnnotations.transactionOf(method)
                .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation)
                .filter("REQUIRES_NEW"::equals)
                .isPresent();
    }

    public boolean loadsBefore(MethodDeclaration method, Optional<Position> before, int depth, Set<Node> removed) {
        if (--remainingMethods < 0) {
            return false;
        }
        if (method.getParameters().stream().anyMatch(parameter -> holdsEntity(parameter.getType()))) {
            return true;
        }
        for (VariableDeclarator variable : method.findAll(VariableDeclarator.class)) {
            if (before.isPresent() && variable.getBegin().filter(pos -> pos.isBefore(before.get())).isEmpty()) {
                continue;
            }
            if (!removed.contains(variable) && holdsEntity(variable.getType())) {
                return true;
            }
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (before.isPresent() && call.getBegin().filter(pos -> pos.isBefore(before.get())).isEmpty()) {
                continue;
            }
            if (removed.contains(call)) {
                continue;
            }
            if (loadsEntity(call)) {
                return true;
            }
            if (depth > 0) {
                for (MethodDeclaration target : graph.targetsOf(call)) {
                    if (target.getBody().isPresent()
                            && !(requiresNew(target) && TransactionScopes.throughProxy(call, target))
                            && loadsBefore(target, Optional.empty(), depth - 1, Set.of())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public boolean loadsEntity(MethodCallExpr call) {
        if (graph.declarationOf(call).filter(declared -> holdsEntity(declared.getType())).isPresent()) {
            return true;
        }
        if (!LOADING.matcher(call.getNameAsString()).matches()) {
            return false;
        }
        if (call.getArguments().stream().anyMatch(arg -> arg.isClassExpr() && holdsEntity(arg.asClassExpr().getType()))) {
            return true;
        }
        return call.getScope()
                .flatMap(this::repositoryType)
                .filter(source -> source == repository && RepositoryEntities.entityOf(source, classes).isEmpty()
                        || RepositoryEntities.entityOf(source, classes).filter(this::includesEntity).isPresent())
                .isPresent();
    }

    public Optional<ClassOrInterfaceDeclaration> repositoryType(Expression receiver) {
        if (LocalTypes.findDeclaration(receiver).orElse(null) instanceof NodeWithType<?, ?> typed
                && typed.getType().isClassOrInterfaceType()) {
            return classes.resolve(typed.getType().asClassOrInterfaceType())
                    .filter(ClassOrInterfaceDeclaration::isInterface);
        }
        return RepositoryEntities.repositoryOf(receiver, classes);
    }

    public boolean holdsEntity(Type type) {
        if (entity.isEmpty()) {
            return false;
        }
        return type.findAll(ClassOrInterfaceType.class).stream()
                .map(classes::resolve)
                .flatMap(Optional::stream)
                .anyMatch(this::includesEntity);
    }

    // Родитель с EAGER-коллекцией уже загрузил строки дочерней таблицы, даже без вызова её репозитория.
    public boolean includesEntity(ClassOrInterfaceDeclaration loaded) {
        if (entity.isEmpty()) {
            return false;
        }
        if (loaded == entity.get()) {
            return true;
        }
        for (FieldDeclaration relation : JpaEntities.relationFields(loaded)) {
            if (eager(relation) && relation.findAll(ClassOrInterfaceType.class).stream()
                    .anyMatch(type -> classes.resolve(type).orElse(null) == entity.get())) {
                return true;
            }
        }
        return false;
    }

    public boolean eager(FieldDeclaration relation) {
        Optional<AnnotationExpr> annotation = Annotations.find(relation, JpaEntities.RELATION_ANNOTATIONS);
        return annotation.flatMap(value -> Queries.member(value, "fetch"))
                .map(value -> value.toString().equals("EAGER") || value.toString().endsWith(".EAGER"))
                .orElseGet(() -> Annotations.hasAny(relation, TO_ONE));
    }
}
