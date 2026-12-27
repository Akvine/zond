package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PublisherTypes;
import ru.akvine.zond.rules.support.ReactiveExecution;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;

/**
 * flux.subscribe() и mono.subscribe(value -> ...) без обработчика ошибки: в Reactor ошибка уходит в
 * onErrorDropped и теряется, в RxJava - превращается в OnErrorNotImplementedException в чужом потоке.
 * Отправка, сохранение или уведомление молча не происходят
 */
@Component
public class SubscribeWithoutErrorHandlerRule extends AbstractRule {
    private static final String SUBSCRIBE = "subscribe";
    // subscribe(), subscribe(onNext): ошибку обработать некому
    private static final int MAX_ARGUMENTS_WITHOUT_ERROR_HANDLER = 1;
    private static final Set<String> PASS_THROUGH = Set.of(
            "name", "tag", "checkpoint", "hide", "cache", "share", "log");
    private static final Set<String> SUBSCRIBER_TYPES = Set.of("Subscriber", "CoreSubscriber", "BaseSubscriber",
            "Observer", "DisposableObserver", "SingleObserver");

    @Override
    public String code() {
        return RuleCodes.SUBSCRIBE_WITHOUT_ERROR_HANDLER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет subscribe() у Mono, Flux и типов RxJava без обработчика ошибки";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        if (!PublisherTypes.present(sourceFile, false)) {
            return List.of();
        }
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> SUBSCRIBE.equals(call.getNameAsString())
                        && call.getArguments().size() <= MAX_ARGUMENTS_WITHOUT_ERROR_HANDLER)
                .filter(call -> call.getScope().filter(PublisherTypes::publisher).isPresent())
                .filter(call -> !handlesErrorsUpstream(call) && !passesSubscriber(call))
                .filter(call -> !TestClasses.isInside(call))
                .map(call -> violation(sourceFile, call,
                        "Подписка без обработчика ошибки. При сбое Reactor может передать ошибку в onErrorDropped,"
                                + " а RxJava — в глобальный обработчик. Добавьте обработчик ошибки в subscribe"
                                + " или обработайте сбой с восстановлением потока. doOnError только наблюдает ошибку."))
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

    private boolean handlesErrorsUpstream(MethodCallExpr subscription) {
        for (MethodCallExpr step : ReactiveExecution.upstream(subscription.getScope().orElseThrow())) {
            String name = step.getNameAsString();
            if (PASS_THROUGH.contains(name)) {
                continue;
            }
            int arity = step.getArguments().size();
            return switch (name) {
                case "onErrorComplete", "empty", "never" -> arity == 0;
                case "onErrorReturn", "onErrorReturnItem" -> arity == 1;
                case "onErrorResume", "onErrorResumeNext" ->
                        arity == 1 && !propagatesError(step.getArgument(0));
                case "just", "justOrEmpty" -> arity > 0;
                default -> false;
            };
        }
        return false;
    }

    private boolean propagatesError(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isMethodReferenceExpr()) {
            return value.asMethodReferenceExpr().getIdentifier().equals("error");
        }
        if (value.isLambdaExpr()) {
            return value.asLambdaExpr().getBody().findFirst(MethodCallExpr.class, call ->
                    call.getNameAsString().equals("error")
                            && call.getScope().filter(PublisherTypes::publisher).isPresent()).isPresent();
        }
        return value.isMethodCallExpr() && value.asMethodCallExpr().getNameAsString().equals("error");
    }

    private boolean passesSubscriber(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return false;
        }
        Expression argument = call.getArgument(0);
        if (argument.isLambdaExpr() || argument.isMethodReferenceExpr()) {
            return false;
        }
        // upstream.subscribe(this): класс сам реализует Observer / Subscriber вместе с onError
        if (argument.isObjectCreationExpr() || argument.isThisExpr()) {
            return true;
        }
        return LocalTypes.typeOf(argument)
                .filter(type -> SUBSCRIBER_TYPES.stream().anyMatch(type::contains))
                .isPresent();
    }
}
