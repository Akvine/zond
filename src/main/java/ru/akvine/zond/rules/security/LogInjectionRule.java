package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractTaintRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogValues;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.Taint;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValidatedLogText;
import ru.akvine.zond.rules.support.privacy.LogScalars;
import ru.akvine.zond.rules.support.privacy.LogTextModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class LogInjectionRule extends AbstractTaintRule {
    private static final Set<String> TEXT_TYPES = Set.of("String", "CharSequence", "StringBuilder", "Object");

    @Override
    public String code() {
        return RuleCodes.LOG_INJECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет запись данных запроса в лог без очистки переводов строк";
    }

    @Override
    public Taint.Sink sink() {
        return Taint.Sink.LOG;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile, Taint taint) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            LogBindings bindings = LogBindings.of(call).orElse(null);
            if (bindings == null || TestClasses.isInside(call)) {
                continue;
            }
            taint.takeConfidence();
            findRawInput(call, bindings, taint).ifPresent(input -> {
                Violation violation = violation(taint, sourceFile, call,
                        "Источник '" + input.source() + "' участвует в записи лога. "
                                + (input.text() ? "Проверьте, исключены ли переводы строк в значении или при выводе."
                                : "Проверьте, попадает ли текст в toString() и как кодируются переводы строк."));
                // В лог уходит объект целиком: попадет ли в запись его строковое поле, зависит от toString()
                violations.add(input.text() ? violation : violation.withConfidence(Confidence.SUSPICION));
            });
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    /**
     * @param text значение - строка либо его тип неизвестен; false - объект, который в лог попадет через toString()
     */
    public record Input(String source, boolean text) {
    }

    public Optional<Input> findRawInput(MethodCallExpr call, LogBindings bindings, Taint taint) {
        for (LogBindings.Field field : bindings.rendered()) {
            Optional<Input> input = rawInput(call, field.value(), taint);
            if (input.isPresent()) {
                return input;
            }
        }
        // Причина печатается отдельно от подстановок, включая текст сообщения исключения.
        for (LogBindings branch : bindings.choices()) {
            if (branch.cause() != null) {
                Optional<Input> cause = rawInput(call, branch.cause(), taint);
                if (cause.isPresent()) {
                    return cause;
                }
            }
        }
        return Optional.empty();
    }

    public Optional<Input> rawInput(MethodCallExpr call, Expression argument, Taint taint) {
        String type = LocalTypes.typeOf(argument).orElse("");
        if (LogScalars.safe(argument, type)) {
            return Optional.empty();
        }
        Optional<Taint.Source> source = taint.findSource(argument)
                .filter(Taint.Source::isDirectInput);
        boolean text = type.isEmpty() || TEXT_TYPES.contains(type);
        if (source.isEmpty() || !type.isEmpty() && LogValues.plainEnum(argument, type)
                || LogValues.brokerQueue(argument) || text && ValidatedLogText.singleLine(call, argument)
                || new LogTextModel(taint.classes()).singleLine(argument, 0)) {
            taint.takeConfidence();
            return Optional.empty();
        }
        return Optional.of(new Input(source.get().toString(), text));
    }
}
