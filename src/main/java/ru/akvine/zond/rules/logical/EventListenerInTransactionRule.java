package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class EventListenerInTransactionRule extends AbstractRule implements ProjectRule {
    private static final String EVENT_LISTENER = "EventListener";

    // Действия, которые нельзя отменить откатом транзакции
    private static final Set<String> IRREVERSIBLE_METHODS = Set.of(
            "send", "convertAndSend", "publish", "postForObject", "postForEntity", "exchange", "sendMessage",
            "sendMail", "sendEmail");

    @Override
    public String code() {
        return RuleCodes.EVENT_LISTENER_IN_TRANSACTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет @EventListener, который работает с БД или отправляет сообщения наружу";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        Set<String> published = transactionalEvents(files);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile file : files) {
            for (MethodDeclaration listener : file.nodesOf(MethodDeclaration.class)) {
                if (!Annotations.has(listener, EVENT_LISTENER) || !dependsOnTransactionOutcome(listener)) {
                    continue;
                }
                boolean transactional = listener.getParameters().stream()
                        .anyMatch(parameter -> published.contains(LocalTypes.typeName(parameter.getType())));
                if (!transactional && frameworkEvent(listener)) {
                    continue;
                }
                String context = transactional ? "В проекте есть публикация такого события из транзакционного метода."
                        : "Проверьте, может ли уведомление прийти до фиксации транзакции издателя.";
                violations.add(violation(file, listener, "@EventListener '" + listener.getNameAsString() + "'. "
                        + context + " Если действие зависит от успешного коммита, рассмотрите @TransactionalEventListener"
                        + " и отдельно учтите публикацию вне транзакции.")
                        .withConfidence(transactional ? Confidence.PROBABLE : Confidence.SUSPICION));
            }
        }
        return violations;
    }

    private Set<String> transactionalEvents(List<SourceFile> files) {
        Set<String> events = new HashSet<>();
        for (SourceFile file : files) {
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("publishEvent") && call.getArguments().size() == 1
                        && Evidence.method(call).flatMap(TransactionalAnnotations::transactionOf).isPresent()
                        && !CodeContexts.isDeferred(call)) {
                    LocalTypes.typeOf(call.getArgument(0)).ifPresent(events::add);
                }
            }
        }
        return events;
    }

    private boolean frameworkEvent(MethodDeclaration method) {
        if (method.getParameters().size() != 1) {
            return false;
        }
        String type = LocalTypes.typeName(method.getParameter(0).getType());
        if (!type.endsWith("Event")) {
            return false;
        }
        String written = method.getParameter(0).getTypeAsString();
        if (written.contains(".")) {
            return frameworkPackage(written);
        }
        return method.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(type)
                        && frameworkPackage(item.getNameAsString()));
    }

    private boolean frameworkPackage(String name) {
        return name.startsWith("org.springframework.boot.context.event.")
                || name.startsWith("org.springframework.context.event.Context")
                || name.startsWith("org.springframework.security.authentication.event.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Слушатель ходит в репозиторий либо делает то, что нельзя откатить
    private boolean dependsOnTransactionOutcome(MethodDeclaration method) {
        return TransactionalAnnotations.isPresent(method)
                || method.findAll(MethodCallExpr.class).stream()
                .anyMatch(call -> Repositories.isRepositoryCall(call)
                        || (call.getScope().isPresent() && IRREVERSIBLE_METHODS.contains(call.getNameAsString())));
    }
}
