package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestTransactions;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Тестовая транзакция привязана к потоку теста и не переносится на сервер или в поток JUnit. */
public final class TestRollbackChecks {
    public enum Kind { PREEMPTIVE, SERVER }

    private static final String ASSERTIONS = "org.junit.jupiter.api.Assertions";
    private static final Set<String> REST_CLIENTS = Set.of(
            "org.springframework.boot.test.web.client.TestRestTemplate",
            "org.springframework.boot.resttestclient.TestRestTemplate");
    private static final Set<String> HTTP_WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> WRITES = Set.of("save", "saveAll", "saveAndFlush", "saveAllAndFlush",
            "insert", "update", "batchUpdate", "executeUpdate", "delete", "deleteAll", "deleteById",
            "persist", "merge", "remove", "deleteAllInBatch");
    private static final Map<String, String> STORAGE = Map.of(
            "JdbcOperations", "org.springframework.jdbc.core.JdbcOperations",
            "JdbcTemplate", "org.springframework.jdbc.core.JdbcTemplate",
            "NamedParameterJdbcTemplate", "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate",
            "NamedParameterJdbcOperations", "org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations",
            "EntityManager", "jakarta.persistence.EntityManager",
            "Session", "org.hibernate.Session", "PreparedStatement", "java.sql.PreparedStatement",
            "Statement", "java.sql.Statement");
    private static final Pattern DML = Pattern.compile("(?is)^\\s*(insert|delete|update|truncate|merge|replace)\\b.*");
    private static final Set<String> SERVER = Set.of("RANDOM_PORT", "DEFINED_PORT");
    private static final int MAX_DEPTH = 3;

    private TestRollbackChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        if (kind == Kind.PREEMPTIVE) {
            scan.calls("assertTimeoutPreemptively").filter(call -> call.getArguments().size() >= 2)
                    .filter(call -> LibrarySymbols.qualified(call, ASSERTIONS))
                    .filter(TestRollbackChecks::rollback)
                    .filter(call -> writesInTask(scan, call.getArgument(1)))
                    .forEach(call -> scan.reportAt(call, "JUnit запускает действие в другом потоке. "
                            + "Откат тестовой транзакции не отменит его запись. Рассмотрите assertTimeout."));
        } else {
            scan.calls("postForEntity", "postForObject", "postForLocation", "patchForObject", "put", "delete", "exchange")
                    .filter(TestRollbackChecks::serverWrite)
                    .filter(TestRollbackChecks::rollback)
                    .filter(TestRollbackChecks::realServer)
                    .forEach(call -> scan.reportAt(call, "Сервер обрабатывает запрос в другом потоке. "
                            + "Если он меняет данные, проверьте их очистку после теста."));
        }
    }

    private static boolean rollback(MethodCallExpr site) {
        MethodDeclaration method = site.findAncestor(MethodDeclaration.class).orElse(null);
        return method != null && !ConstantValues.isUnreachable(site, method)
                && TestTransactions.completion(method) == TestTransactions.Completion.ROLLBACK;
    }

    private static boolean serverWrite(MethodCallExpr call) {
        if (call.getScope().isEmpty() || call.getArguments().isEmpty()) {
            return false;
        }
        if (call.getNameAsString().equals("exchange") && (call.getArguments().size() < 2
                || !HTTP_WRITES.contains(LibrarySymbols.constantName(call.getArgument(1))))) {
            return false;
        }
        Expression client = call.getScope().get();
        if (mocked(client) || REST_CLIENTS.stream().noneMatch(type -> LibraryTypes.isType(client, type))) {
            return false;
        }
        return !ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance)
                .map(String.class::cast).filter(url -> url.startsWith("http://") || url.startsWith("https://")).isPresent();
    }

    private static boolean realServer(MethodCallExpr site) {
        ClassOrInterfaceDeclaration owner = site.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        Optional<AnnotationExpr> test = Annotations.findEffective(owner, Set.of("SpringBootTest"))
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.boot.test.context"));
        return test.stream().flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of("webEnvironment")).stream())
                .map(LibrarySymbols::constantName).anyMatch(SERVER::contains);
    }

    private static boolean writesInTask(Review scan, Expression task) {
        if (task instanceof MethodReferenceExpr reference) {
            return WRITES.contains(reference.getIdentifier()) && storage(reference.getScope());
        }
        if (!task.isLambdaExpr()) {
            return false;
        }
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return writes(scan, task.asLambdaExpr().getBody(), seen, MAX_DEPTH);
    }

    private static boolean writes(Review scan, Node body, Set<MethodDeclaration> seen, int depth) {
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(call, body) || ConstantValues.isUnreachable(call, body)
                    || call.getScope().filter(TestRollbackChecks::mocked).isPresent()) {
                continue;
            }
            String action = call.getNameAsString();
            boolean executeDml = action.equals("execute") && !call.getArguments().isEmpty()
                    && ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance)
                    .map(String.class::cast).filter(text -> DML.matcher(text).matches()).isPresent();
            if ((executeDml || WRITES.contains(action)) && (call.getScope().filter(TestRollbackChecks::storage).isPresent()
                    || Repositories.isRepositoryByType(call) && Repositories.isRepositoryCall(call))) {
                return true;
            }
            if (depth > 0 && seen.size() < 40) {
                for (MethodDeclaration target : scan.graph().targetsOf(call)) {
                    if (target.getBody().isPresent() && seen.add(target)
                            && writes(scan, target.getBody().get(), seen, depth - 1)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean storage(Expression receiver) {
        String type = LocalTypes.typeOf(receiver).orElse("");
        String api = STORAGE.get(type);
        return api != null && !mocked(receiver) && (LibraryTypes.compatible(receiver, type, api)
                || type.equals("EntityManager") && LibraryTypes.compatible(receiver, type, "javax.persistence.EntityManager"));
    }

    private static boolean mocked(Expression receiver) {
        Node node = LocalTypes.aliasRoot(receiver).orElse(null);
        if (node instanceof VariableDeclarator variable && variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return Annotations.hasAny(field, Set.of("Mock", "MockBean", "MockitoBean"));
        }
        return false;
    }
}
