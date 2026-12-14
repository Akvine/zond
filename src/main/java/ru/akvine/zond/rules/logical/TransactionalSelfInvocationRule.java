package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ErrorPath;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProxyAnnotations;
import ru.akvine.zond.rules.support.ProxyAnnotations.SelfInvocation;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class TransactionalSelfInvocationRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.TRANSACTIONAL_SELF_INVOCATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы @Transactional-методов из того же класса (self-invocation)";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            for (SelfInvocation invocation : ProxyAnnotations.selfInvocations(type, Set.of("Transactional"))) {
                describeProblem(type, invocation).ifPresent(message -> {
                    Violation issue = violation(sourceFile, invocation.call(), message);
                    violations.add(explainPaths() ? ErrorPath.selfInvocation(issue, sourceFile, invocation.call(),
                            invocation.callee(), "Transactional") : issue);
                });
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public Optional<String> describeProblem(ClassOrInterfaceDeclaration type, SelfInvocation invocation) {
        String prefix = "Вызов @Transactional-метода '" + invocation.callee().getNameAsString() + "' из метода '"
                + invocation.caller().getNameAsString() + "' того же класса идет в обход Spring-прокси: ";
        AnnotationExpr annotation = invocation.annotation();
        boolean active = TransactionScopes.enclosingCallback(invocation.call())
                .map(callback -> !CodeContexts.isDeferred(invocation.call(), callback))
                .orElseGet(() -> !CodeContexts.isDeferred(invocation.call())
                        && isTransactional(type, invocation.caller(), new HashSet<>()));
        if (active) {
            return TransactionalAnnotations.findOwnBehaviorPropagation(annotation)
                    .map(mode -> prefix + mode + " не сработает, метод выполнится в транзакции вызывающего");
        }
        if (TransactionalAnnotations.excludesTransaction(annotation) || TransactionalAnnotations.supportsOnly(annotation)) {
            return Optional.empty();
        }
        if (TransactionalAnnotations.mandatory(annotation)) {
            return Optional.of(prefix + "прокси не проверит наличие обязательной транзакции (MANDATORY)");
        }
        return Optional.of(prefix + "транзакция не будет открыта");
    }

    /** Закрытый помощник может наследовать транзакцию всех своих вызывающих методов. */
    public boolean isTransactional(ClassOrInterfaceDeclaration type, MethodDeclaration method, Set<String> visited) {
        if (!method.isPrivate()) {
            return !Annotations.has(method, "PostConstruct") && TransactionScopes.isTransactional(method);
        }
        if (!visited.add(method.getSignature().asString())) {
            return false;
        }
        List<MethodDeclaration> callers = type.getMethods().stream()
                .filter(candidate -> candidate != method && candidate.findAll(MethodCallExpr.class).stream()
                        .anyMatch(call -> call.getNameAsString().equals(method.getNameAsString())
                                && Nodes.enclosingCallable(call).orElse(null) == candidate
                                && TransactionScopes.selfCall(call)
                                && MethodCalls.findCallee(call, List.of(method)).isPresent()))
                .toList();
        return !callers.isEmpty() && callers.stream().allMatch(other -> isTransactional(type, other, new HashSet<>(visited)));
    }
}
