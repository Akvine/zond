package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ExceptionHierarchy;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Фильтр исключений и отдельное решение о восстановлении после последней попытки. */
public record RetryFailures(AnnotationExpr policy, Set<String> included, Set<String> excluded,
                            Set<String> notRecoverable) {
    private static final Set<String> INCLUDE = Set.of("value", "include", "includes", "retryFor");
    private static final Set<String> EXCLUDE = Set.of("exclude", "excludes", "noRetryFor");

    public static RetryFailures of(RetryPolicy policy) {
        AnnotationExpr source = policy.annotation();
        return new RetryFailures(source, classes(source, INCLUDE), classes(source, EXCLUDE),
                classes(source, Set.of("notRecoverable")));
    }

    public static Set<String> classes(AnnotationExpr annotation, Set<String> names) {
        if (annotation == null) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (Expression value : AnnotationValues.expressions(annotation, names)) {
            if (value.isClassExpr()) {
                result.add(LocalTypes.typeName(value.asClassExpr().getType()));
            }
        }
        return Set.copyOf(result);
    }

    public static List<String> hierarchy(Node site, String failure) {
        return switch (failure) {
            case "RestClientException" -> List.of(failure, "NestedRuntimeException", "RuntimeException",
                    "Exception", "Throwable");
            case "ResourceAccessException", "RestClientResponseException" -> List.of(failure, "RestClientException",
                    "NestedRuntimeException", "RuntimeException", "Exception", "Throwable");
            case "HttpClientErrorException", "HttpServerErrorException" -> List.of(failure, "HttpStatusCodeException",
                    "RestClientResponseException", "RestClientException", "NestedRuntimeException", "RuntimeException",
                    "Exception", "Throwable");
            default -> ExceptionHierarchy.of(site, failure);
        };
    }

    public boolean retries(String failure) {
        if (policy == null || failure.isBlank()) {
            return true;
        }
        List<String> names = hierarchy(policy, failure);
        // Более точная настройка подкласса имеет приоритет в Spring Retry.
        for (String type : names) {
            if (excluded.contains(type)) {
                return false;
            }
            if (included.contains(type)) {
                return true;
            }
        }
        return included.isEmpty() || !names.contains("Throwable");
    }

    public boolean handles(String failure) {
        return policy == null || hierarchy(policy, failure).stream().noneMatch(notRecoverable::contains);
    }

    public boolean canRepeat() {
        return included.isEmpty() ? !excluded.contains("Throwable") : included.stream().anyMatch(this::retries);
    }

    public boolean transport() {
        if (policy == null || retries("RestClientException")) {
            return true;
        }
        // Проверка причины может включать IOException, вложенную клиентом в RuntimeException.
        if (included.stream().anyMatch(name -> retries(name)
                && (hierarchy(policy, name).contains("RestClientException")
                || hierarchy(policy, name).contains("IOException") || !hierarchy(policy, name).contains("Throwable")))) {
            return true;
        }
        return included.isEmpty() && !excluded.contains("Throwable") && !excluded.contains("Exception")
                && !excluded.contains("RestClientException") && !excluded.contains("RuntimeException");
    }

    public static String directThrow(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1) {
            return "";
        }
        return thrown(method.getBody().get().getStatement(0));
    }

    public static String thrown(Statement statement) {
        if (statement instanceof ThrowStmt exit && Nodes.unwrap(exit.getExpression()) instanceof ObjectCreationExpr error
                && error.getArguments().stream().allMatch(Expression::isLiteralExpr)) {
            return error.getType().getNameAsString();
        }
        return "";
    }
}
