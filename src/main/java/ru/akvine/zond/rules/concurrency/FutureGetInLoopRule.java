package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.concurrent.AwaitedValues;
import ru.akvine.zond.rules.support.concurrent.DelegatedWaits;
import ru.akvine.zond.rules.support.concurrent.FutureInputs;
import ru.akvine.zond.rules.support.concurrent.WaitDependencies;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class FutureGetInLoopRule extends AbstractRule implements ProjectRule {
    // kafkaTemplate.send(topic, message), producer.send(record): отправка возвращает Future подтверждения брокера
    private static final Set<String> SENDS = Set.of("send", "sendDefault");
    private static final Pattern MESSAGE_PRODUCER = Pattern.compile("(?i).*(kafka|producer).*");
    private final int targetJava;

    public FutureGetInLoopRule() {
        this(0);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FutureGetInLoopRule(@org.springframework.beans.factory.annotation.Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.FUTURE_GET_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет запуск задачи и ожидание ее результата на одной и той же итерации цикла";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        CallGraph graph = CallGraph.of(sources);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sources) {
            violations.addAll(check(source, graph));
        }
        return violations;
    }

    public List<Violation> check(SourceFile sourceFile, CallGraph graph) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!WaitDependencies.blocking(call) && !DelegatedWaits.accepts(call, graph)) {
                continue;
            }

            // Сначала запустить все задачи, а потом в цикле собрать результаты - нормально.
            // Ошибка - когда задача запускается и тут же ожидается на той же итерации
            Node iteration = Loops.enclosingIteration(call).orElse(null);
            if (iteration == null || !WaitDependencies.immediate(call, iteration)) {
                continue;
            }
            Optional<MethodCallExpr> start = AwaitedValues.first(call, graph, WaitDependencies::blocking,
                    (task, site) -> isAsyncStart(task) && Loops.enclosingIteration(site).orElse(null) == iteration
                            && WaitDependencies.immediate(site, iteration));
            if (start.isEmpty() || !StreamDemand.mayRepeat(call, targetJava)) {
                continue;
            }
            String wait = call.getNameAsString() + "(...)";
            String message = isMessageSend(start.get())
                    ? "Вызов " + wait + " в цикле ждёт подтверждения брокера. Следующая отправка задерживается."
                    + " Проверьте возможность отправить ограниченную пачку и дождаться подтверждений вместе."
                    : "Вызов " + wait + " в цикле ждёт результат " + start.get().getNameAsString()
                    + "(...) с той же итерации. Проверьте возможность запускать независимые задачи ограниченными пачками.";
            violations.add(violation(sourceFile, call, message));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    public boolean isAsyncStart(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("runAsync") || name.equals("supplyAsync")) {
            return FutureInputs.factory(call);
        }
        if (name.equals("submit")) {
            return Evidence.asyncCall(call);
        }
        if (name.equals("schedule") && call.getArguments().size() == 3) {
            return call.getScope().flatMap(LocalTypes::typeOf)
                    .map(type -> type.contains("Executor") || type.equals("TaskScheduler")).orElse(true);
        }
        return isMessageSend(call);
    }

    // Отправка в Kafka: kafkaTemplate.send(...), producer.send(record)
    private boolean isMessageSend(MethodCallExpr call) {
        return SENDS.contains(call.getNameAsString()) && call.getScope()
                .filter(scope -> MESSAGE_PRODUCER.matcher(MethodCalls.receiverName(scope)).matches())
                .isPresent();
    }
}
