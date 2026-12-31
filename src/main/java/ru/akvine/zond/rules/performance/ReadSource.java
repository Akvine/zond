package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcClientCall;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ProxyAnnotations;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryRead;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Непосредственное чтение. Внутренний ключ содержит SQL, заголовок для пользователя содержит только имена. */
public record ReadSource(String key, String title, String name, boolean identityLookup, int firstArgument,
                         JdbcClientCall command) {
    private static final Pattern READ = Pattern.compile("(find|get|read|query|search|load|fetch|select|count|exists)\\w*");
    private static final Pattern CHANGING = Pattern.compile(
            "Next(?:[A-Z]|$)|[Ii]ncrement|[Gg]enerate|[Ll]ock(?:[A-Z]|$)|ForUpdate|[Rr]andom|[Rr]eference");
    private static final Pattern SELECT = Pattern.compile("(?i)^\\s*(?:select|with|values|from)\\b");
    private static final Pattern UNSTABLE = Pattern.compile(
            "(?i)\\b(?:for\\s+(?:(?:no\\s+)?key\\s+)?(?:update|share)|skip\\s+locked|lock\\s+in\\s+share"
                    + "|updlock|xlock|next\\s+value\\s+for|nextval|current_timestamp|current_time|current_date"
                    + "|sysdate|systimestamp|insert|delete|update|merge)\\b"
                    + "|\\b(?:clock_timestamp|now|random|rand|uuid|newid|getdate|gen_random_uuid)\\s*\\(");
    private static final Set<String> BY_KEY = Set.of("findById", "getById");
    private static final Set<String> DEFERRED = Set.of("Flux", "Mono", "Stream", "Publisher", "Flowable", "Uni", "Multi");

    public ReadSource(String key, String title, String name, boolean identityLookup, int firstArgument) {
        this(key, title, name, identityLookup, firstArgument, null);
    }

    public static boolean candidate(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getScope().isPresent() && (READ.matcher(name).matches() && !CHANGING.matcher(name).find()
                || JdbcClientCall.result(name) && !name.equals("stream") && call.getArguments().isEmpty());
    }

    public static Optional<ReadSource> direct(MethodCallExpr call, CallGraph graph, ProjectClasses classes) {
        if (!candidate(call)) {
            return Optional.empty();
        }
        Expression scope = call.getScope().orElseThrow();
        String name = call.getNameAsString();
        if (JdbcClientCall.result(name)) {
            JdbcClientCall command = JdbcClientCall.of(call);
            if (command == null || command.sql() == null || command.query() == null) {
                return Optional.empty();
            }
            String title = call.findAncestor(MethodDeclaration.class).map(ReadSource::qualifiedName).orElse("JdbcClient." + name);
            return QueryTexts.constant(command.sql().getArgument(0)).filter(ReadSource::stableQuery)
                    .map(sql -> new ReadSource("client." + name + ":" + sql, title, name, false, 0, command));
        }
        if (name.startsWith("query") && !call.getArguments().isEmpty() && JdbcBatches.isJdbcTemplate(scope)) {
            String title = call.findAncestor(MethodDeclaration.class).map(ReadSource::qualifiedName).orElse("JdbcTemplate." + name);
            return QueryTexts.constant(call.getArgument(0)).filter(ReadSource::stableQuery)
                    .map(sql -> new ReadSource(name + ":" + sql, title, name, false, 1));
        }
        Optional<ClassOrInterfaceDeclaration> repository = RepositoryEntities.repositoryOf(scope, classes);
        if (repository.filter(repo -> Queries.isSpringDataRepository(repo, classes)).isEmpty()
                && !Repositories.isRepositoryCall(call)) {
            return Optional.empty();
        }
        MethodDeclaration declared = graph.declarationOf(call).orElse(null);
        if (declared != null && (cached(call, declared) || restricted(declared) || QueryRead.inMemory(declared))) {
            return Optional.empty();
        }
        if (QueryRead.reactive(call)) {
            return Optional.empty();
        }
        String receiver = LocalTypes.typeOf(scope).orElseGet(() -> MethodCalls.receiverName(scope));
        String title = receiver + "." + name;
        String signature = declared == null ? "" : declared.getSignature().asString();
        boolean identity = BY_KEY.contains(name) && repository.filter(repo -> repo.getExtendedTypes().stream()
                .anyMatch(parent -> parent.getNameAsString().equals("JpaRepository"))).isPresent()
                && (declared == null || !Annotations.hasAny(declared, Set.of("Query", "EntityGraph", "NativeQuery"))
                && !TransactionScopes.leavesTransaction(call, declared));
        return Optional.of(new ReadSource(title + ":" + signature, title, name, identity, 0));
    }

    public static boolean restricted(MethodDeclaration method) {
        return Annotations.hasAny(method, Set.of("Lock", "Modifying"))
                || DEFERRED.contains(LocalTypes.typeName(method.getType()))
                || Queries.find(method).flatMap(Queries::text).filter(sql -> !stableQuery(sql)).isPresent();
    }

    public static boolean stableQuery(String sql) {
        SqlLexer.Result parsed = SqlLexer.scan(sql, false);
        return parsed.complete() && SELECT.matcher(parsed.text()).find() && !UNSTABLE.matcher(parsed.text()).find();
    }

    /** Вызов внутри самого сервиса обходит кеширующий прокси. */
    public static boolean cached(MethodCallExpr call, MethodDeclaration target) {
        if (!(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !TransactionScopes.throughProxy(call, target)) {
            return false;
        }
        Optional<AnnotationExpr> advice = ProxyAnnotations.advice(target, owner, Set.of("Cacheable"),
                ProjectDeclarations.of(target).ancestors(owner));
        return advice.filter(a -> !"false".equalsIgnoreCase(Evidence.member(a, "condition").trim())
                && !"true".equalsIgnoreCase(Evidence.member(a, "unless").trim())).isPresent();
    }

    public static String qualifiedName(MethodDeclaration method) {
        return method.findAncestor(TypeDeclaration.class)
                .map(type -> ((TypeDeclaration<?>) type).getNameAsString() + ".")
                .orElse("") + method.getNameAsString();
    }

    public ReadSource separateContext() {
        return identityLookup ? new ReadSource(key, title, name, false, firstArgument) : this;
    }
}
