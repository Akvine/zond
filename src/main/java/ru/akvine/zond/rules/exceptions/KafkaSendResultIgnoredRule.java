package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectWords;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.KafkaPublishing;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class KafkaSendResultIgnoredRule extends AbstractRule implements ProjectRule {
    // Свой слушатель отправки получает каждую ошибку, а внутри транзакции она всплывет при коммите
    private static final Set<String> HANDLED_ELSEWHERE = Set.of("ProducerListener", "setProducerListener");

    @Override
    public String code() {
        return RuleCodes.KAFKA_SEND_RESULT_IGNORED_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет отправку в Kafka, результат которой никто не проверяет";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        List<Node> handlers = listeners(sourceFiles);
        Modules modules = handlers.isEmpty() ? null : Modules.of(sourceFiles);
        for (SourceFile sourceFile : sourceFiles) {
            for (ExpressionStmt statement : sourceFile.nodesOf(ExpressionStmt.class)) {
                Expression expression = Nodes.unwrap(statement.getExpression());
                if (!expression.isMethodCallExpr()) {
                    continue;
                }
                MethodCallExpr call = expression.asMethodCallExpr();
                if (Messaging.isKafkaSend(call) && !TestClasses.isInside(call)
                        && !KafkaPublishing.callback(call) && !KafkaPublishing.transactional(call)
                        && !handled(call, handlers, modules)) {
                    violations.add(violation(sourceFile, call,
                            "Результат '" + Messaging.describeSend(call).orElse(call.getNameAsString()) + "(...)'"
                                    + " не используется. При асинхронном сбое метод может завершиться успешно. "
                                    + "Обработайте результат отправки или дождитесь подтверждения с таймаутом"));
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }

    private List<Node> listeners(List<SourceFile> sources) {
        if (!ProjectWords.hasAny(sources, HANDLED_ELSEWHERE)) {
            return List.of();
        }
        List<Node> result = new ArrayList<>();
        for (SourceFile source : sources) {
            source.nodesOf(ClassOrInterfaceDeclaration.class).stream()
                    .filter(type -> type.getImplementedTypes().stream()
                            .anyMatch(contract -> contract.getNameAsString().equals("ProducerListener")))
                    .filter(type -> !TestClasses.isInside(type)).forEach(result::add);
            source.nodesOf(MethodDeclaration.class).stream().filter(method -> Annotations.has(method, "Bean")
                            && "ProducerListener".equals(LocalTypes.typeName(method.getType())))
                    .filter(method -> !TestClasses.isInside(method)).forEach(result::add);
            source.nodesOf(MethodCallExpr.class).stream()
                    .filter(call -> Evidence.named(call, "setProducerListener") && call.getArguments().size() == 1
                            && !call.getArgument(0).isNullLiteralExpr() && KafkaPublishing.template(call))
                    .filter(call -> !TestClasses.isInside(call)).forEach(result::add);
        }
        return result;
    }

    private boolean handled(MethodCallExpr send, List<Node> handlers, Modules modules) {
        if (handlers.isEmpty() || send.getScope().filter(KafkaPublishing::producer).isPresent()) {
            return false;
        }
        for (Node node : handlers) {
            if (modules.areSeparate(send, node)) {
                continue;
            }
            if (!(node instanceof MethodCallExpr register)) {
                return true;
            }
            if (Evidence.sameReceiver(send, register) && (Evidence.method(register).equals(Evidence.method(send))
                    ? Evidence.before(register, send) && !Branches.isConditionalBefore(register, send)
                    : register.getScope().flatMap(LocalTypes::findDeclaration).isPresent())) {
                return true;
            }
        }
        return false;
    }
}
