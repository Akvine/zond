package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StringLiterals;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

@Component
public class LogConcatenationRule extends AbstractRule {
    private static final Set<String> ALWAYS_ENABLED = Set.of("warn", "error", "fatal", "severe", "warning");

    private static final String STRING = "String";
    private static final String FORMAT = "format";

    @Override
    public String code() {
        return RuleCodes.LOG_CONCATENATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сообщения логгера, собранные конкатенацией или String.format";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(Loggers::isLogCall)
                .filter(call -> call.getArguments().stream().anyMatch(this::isBuiltEagerly))
                .filter(call -> !isUnderLevelCheck(call))
                .filter(this::isWorthLazyMessage)
                .map(call -> violation(sourceFile, call,
                        "Для " + call.getScope().orElseThrow() + "." + call.getNameAsString() + "(...) строка"
                                + " формируется до проверки уровня логирования. Перенесите постоянный текст"
                                + " в шаблон и передайте значения отдельно или проверьте уровень до вызова."))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    /**
     * Подстановка экономит работу, только когда сообщение могут не записать. Уровни warn и error включены
     * всегда, и запись на них - редкое событие: строка нужна в любом случае. Сообщение при запуске приложения
     * собирается один раз. Исключение - цикл: там цена умножается на число проходов
     */
    private boolean isWorthLazyMessage(MethodCallExpr call) {
        if (Nodes.enclosingLoop(call).isPresent()) {
            return true;
        }
        return !ALWAYS_ENABLED.contains(call.getNameAsString()) && !CodeContexts.isStartup(call);
    }

    // "id=" + id либо String.format("id=%s", id); конкатенация одних литералов склеивается компилятором
    private boolean isBuiltEagerly(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS) {
            return StringLiterals.textOf(value).isEmpty() && ConstantValues.evaluate(value).isEmpty()
                    && (stringOperand(sum.getLeft()) || stringOperand(sum.getRight()));
        }
        return value instanceof MethodCallExpr call && call.getNameAsString().equals(FORMAT)
                && MethodCalls.isStaticCallOn(call, "java.lang.String");
    }

    private boolean stringOperand(Expression operand) {
        Deque<Expression> pending = new ArrayDeque<>();
        pending.push(operand);
        while (!pending.isEmpty()) {
            Expression value = Nodes.unwrap(pending.pop());
            if (value instanceof BinaryExpr sum && sum.getOperator() == BinaryExpr.Operator.PLUS) {
                pending.push(sum.getRight());
                pending.push(sum.getLeft());
            } else if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()
                    || LocalTypes.typeOf(value).filter(STRING::equals).isPresent()) {
                return true;
            }
        }
        return false;
    }

    // Учитываем направление ветки, уровень и сам логгер.
    private boolean isUnderLevelCheck(MethodCallExpr call) {
        String level = call.getNameAsString();
        String expected = "is" + Character.toUpperCase(level.charAt(0)) + level.substring(1) + "Enabled";
        return Guards.isProven(call, (condition, truth) -> truth && condition instanceof MethodCallExpr check
                && check.getNameAsString().equals(expected) && check.getScope().equals(call.getScope()), ignored -> false);
    }
}
