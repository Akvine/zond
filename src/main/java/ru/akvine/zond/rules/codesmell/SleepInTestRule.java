package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.regex.Pattern;

@Component
public class SleepInTestRule extends AbstractRule {
    private static final Pattern VIRTUAL_CLOCK = Pattern.compile("(?i).*(time|clock|timer|ticker|scheduler)");
    private static final String SLEEP = "sleep";
    private static final Pattern TIME_DEPENDENT = Pattern.compile(
            "(?i)expir|delay|throttl|refill|timeout|overTime|idlePeriod|blockWhen|counterReset|rateLimit");

    @Override
    public String code() {
        return RuleCodes.SLEEP_IN_TEST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Thread.sleep() в тестах";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // Thread.sleep(...), TimeUnit.SECONDS.sleep(...)
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> SLEEP.equals(call.getNameAsString()) && call.getScope().isPresent())
                .filter(call -> !isVirtualClock(call.getScope().get()))
                .filter(TestClasses::isInside)
                .map(call -> violation(sourceFile, call, advice(call)))
                .toList();
    }

    private String advice(MethodCallExpr call) {
        String test = call.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getNameAsString).orElse("");
        boolean elapsed = TIME_DEPENDENT.matcher(test).find() || TIME_DEPENDENT.matcher(call.getArguments().toString()).find();
        String alternative = elapsed ? "Для проверки истечения времени используйте управляемые часы или планировщик."
                : "При ожидании фоновой операции дождитесь её завершения с ограничением времени.";
        if (call.findAncestor(LambdaExpr.class).isPresent()) {
            return "'" + call + "' блокирует поток, выполняющий лямбда-выражение в тесте. "
                    + "Проверьте, нужна ли для этого сценария реальная задержка.";
        }
        return "'" + call + "' останавливает поток теста. " + alternative;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // Правило проверяет сами тесты
    @Override
    public boolean appliesToTests() {
        return true;
    }

    /**
     * time.sleep(100) у MockTime, clock.sleep(...), timer.sleep(...): тестовые часы переводят виртуальное время
     * вперед и поток не останавливают. Настоящая пауза - Thread.sleep, TimeUnit.SECONDS.sleep и подобные
     */
    private boolean isVirtualClock(Expression scope) {
        String receiver = MethodCalls.receiverName(scope);
        return VIRTUAL_CLOCK.matcher(receiver).matches()
                || LocalTypes.typeOf(scope).filter(type -> VIRTUAL_CLOCK.matcher(type).matches()).isPresent();
    }
}
