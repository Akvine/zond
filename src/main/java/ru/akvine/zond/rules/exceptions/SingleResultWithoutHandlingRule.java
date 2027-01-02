package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;

@Component
public class SingleResultWithoutHandlingRule extends AbstractRule implements ProjectRule {
    private static final String GET_SINGLE_RESULT = "getSingleResult";
    private static final String QUERY_FOR_OBJECT = "queryForObject";

    private static final Set<String> GENERAL = Set.of("RuntimeException", "Exception", "Throwable");
    private static final Set<String> JPA = Set.of("NoResultException", "PersistenceException");
    private static final Set<String> JDBC = Set.of(
            "EmptyResultDataAccessException", "IncorrectResultSizeDataAccessException", "DataAccessException");

    @Override
    public String code() {
        return RuleCodes.SINGLE_RESULT_WITHOUT_HANDLING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет getSingleResult() и queryForObject() без обработки пустого результата";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        return files.stream().flatMap(sourceFile -> sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(this::expectsSingleRow)
                .filter(call -> !TestClasses.isInside(call) && !isHandled(call))
                .filter(call -> !SingleResultQueries.returnsRow(call, files))
                .map(call -> violation(sourceFile, call, "'" + call.getNameAsString()
                        + "(...)' при отсутствии строки выбросит " + exception(call)
                        + ". Если отсутствие данных допустимо, обработайте его явно."
                        + optionalAdvice(call))))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }

    private boolean expectsSingleRow(MethodCallExpr call) {
        String method = call.getNameAsString();
        return GET_SINGLE_RESULT.equals(method) && call.getArguments().isEmpty() && call.getScope().isPresent()
                || QUERY_FOR_OBJECT.equals(method) && !call.getArguments().isEmpty();
    }

    private String optionalAdvice(MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof MethodCallExpr wrapper
                && wrapper.getNameAsString().equals("ofNullable") && wrapper.getArguments().size() == 1
                && wrapper.getArgument(0) == call && wrapper.getScope().filter(scope ->
                scope.toString().equals("Optional") || scope.toString().equals("java.util.Optional")).isPresent()) {
            return " Обёртка Optional.ofNullable не перехватывает исключение.";
        }
        return "";
    }

    private String exception(MethodCallExpr call) {
        return GET_SINGLE_RESULT.equals(call.getNameAsString()) ? "NoResultException" : "EmptyResultDataAccessException";
    }

    private boolean isHandled(MethodCallExpr call) {
        Node child = call;
        Node current = call.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof LambdaExpr) {
                return false;
            }
            if (current instanceof BodyDeclaration<?>) {
                return current instanceof MethodDeclaration method && (method.getThrownExceptions().stream()
                        .map(LocalTypes::typeName).anyMatch(exception(call)::equals) || SingleRowDelegates.forwards(call, method));
            }
            if (current instanceof TryStmt statement && statement.getTryBlock() == child
                    && statement.getCatchClauses().stream()
                    .anyMatch(clause -> handles(clause.getParameter().getType(), call))) {
                return true;
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean handles(Type type, MethodCallExpr call) {
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().anyMatch(part -> handles(part, call));
        }
        String name = LocalTypes.typeName(type);
        Set<String> hierarchy = GET_SINGLE_RESULT.equals(call.getNameAsString()) ? JPA : JDBC;
        return GENERAL.contains(name) || hierarchy.contains(name);
    }
}
