package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CheckedExceptionPaths;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.RollbackDefaults;
import ru.akvine.zond.rules.support.TestTransactions;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class TransactionalRollbackForCheckedExceptionRule implements ProjectRule {
    // Методы этих интерфейсов проверяемых исключений не бросают: @SneakyThrows над runnable.run() ничего не прячет
    private static final Set<String> SAFE_FUNCTIONAL_TYPES = Set.of(
            "Runnable", "Supplier", "Consumer", "BiConsumer", "Function", "BiFunction", "Predicate", "BiPredicate",
            "UnaryOperator", "BinaryOperator", "BooleanSupplier", "IntSupplier", "LongSupplier", "DoubleSupplier");
    private static final String UNKNOWN_NOTE = ". Класс исключения в проекте и библиотеках найти не удалось: если это"
            + " наследник RuntimeException, транзакция откатится и находка ложная, поэтому это подозрение";

    @Override
    public String name() {
        return getClass().getSimpleName();
    }

    @Override
    public String code() {
        return RuleCodes.TRANSACTIONAL_ROLLBACK_FOR_CHECKED_EXCEPTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет @Transactional без rollbackFor над методами, которые бросают checked-исключения,"
                + " в том числе скрытые за @SneakyThrows";
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        RollbackDefaults defaults = new RollbackDefaults(sources);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sources) {
            inspect(source, defaults, violations);
        }
        return violations;
    }

    public void inspect(SourceFile sourceFile, RollbackDefaults defaults, List<Violation> violations) {
        List<MethodDeclaration> methods = sourceFile.nodesOf(MethodDeclaration.class);
        CheckedExceptionPaths paths = new CheckedExceptionPaths(methods);
        for (MethodDeclaration method : methods) {
            if (method.isPrivate() || !paths.candidate(method)) {
                continue;
            }
            AnnotationExpr transaction = TransactionalAnnotations.transactionOf(method).orElse(null);
            if (transaction == null || TransactionalAnnotations.supportsOnly(transaction)
                    || TestTransactions.completion(method) != TestTransactions.Completion.APPLICATION) {
                continue;
            }
            boolean allExceptions = defaults.allExceptions(sourceFile);
            CheckedExceptionPaths.Analysis analysis = paths.inspect(method);
            List<CheckedExceptionPaths.Exit> exits = analysis.exits();
            if (exits.isEmpty()) {
                if (!allExceptions && analysis.unresolvedHiddenCall() && !callsOnlySafeFunctions(method)
                        && !TransactionalAnnotations.hasRollbackRule(transaction)) {
                    String prefix = CheckedExceptionPaths.hidesChecked(method)
                            ? "@SneakyThrows на @Transactional-методе '"
                            : "Вызов помощника с @SneakyThrows из @Transactional-метода '";
                    violations.add(violation(sourceFile, method, prefix
                            + method.getNameAsString() + "' может пробросить проверяемое исключение без throws."
                            + " Задайте rollbackFor для исключений, при которых требуется откат"));
                }
                continue;
            }
            List<CheckedExceptionPaths.Exit> uncovered = exits.stream()
                    .filter(exit -> !TransactionalAnnotations.coversChecked(transaction, exit.hierarchy(), allExceptions))
                    .toList();
            if (uncovered.isEmpty()) {
                continue;
            }
            boolean known = uncovered.stream().anyMatch(CheckedExceptionPaths.Exit::checked);
            String names = uncovered.stream().map(CheckedExceptionPaths.Exit::type).collect(Collectors.joining(", "));
            boolean explicit = uncovered.stream().allMatch(exit ->
                    TransactionalAnnotations.rollbackDecision(transaction, exit.hierarchy())
                            == TransactionalAnnotations.RollbackDecision.EXCLUDE);
            String message = explicit
                    ? "Метод '" + method.getNameAsString() + "' может выбросить " + names
                            + ". Правило noRollbackFor или dontRollbackOn исключает откат при таком выходе."
                            + " Проверьте, что изменения следует сохранить"
                    : "@Transactional без подходящего rollbackFor над методом '" + method.getNameAsString()
                            + "', который может бросить checked-исключение " + names
                            + ". При таком выходе Spring по умолчанию не откатит транзакцию";
            Violation finding = violation(sourceFile, method, message + (known ? "" : UNKNOWN_NOTE));
            violations.add(known && !explicit ? finding : finding.withConfidence(Confidence.SUSPICION));
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public Violation violation(SourceFile sourceFile, MethodDeclaration method, String message) {
        return new Violation(errorLevel(), errorType(), code(), name(), sourceFile.path(),
                method.getBegin().map(position -> position.line).orElse(0), message);
    }

    // execute(Runnable task) { task.run(); }: все вызовы в теле - методы функциональных интерфейсов из параметров
    public boolean callsOnlySafeFunctions(MethodDeclaration method) {
        Set<String> safeParameters = method.getParameters().stream()
                .filter(parameter -> SAFE_FUNCTIONAL_TYPES.contains(LocalTypes.typeName(parameter.getType())))
                .map(parameter -> parameter.getNameAsString())
                .collect(Collectors.toSet());
        List<MethodCallExpr> calls = method.findAll(MethodCallExpr.class);
        return !safeParameters.isEmpty() && !calls.isEmpty() && calls.stream()
                .allMatch(call -> call.getScope()
                        .filter(scope -> scope.isNameExpr()
                                && safeParameters.contains(scope.asNameExpr().getNameAsString()))
                        .isPresent());
    }
}
