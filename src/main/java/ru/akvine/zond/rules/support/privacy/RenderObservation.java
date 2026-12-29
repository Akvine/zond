package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.function.BiFunction;
import java.util.function.Function;

/** Ссылки читаются при выводе владельца. Текст, уже помещённый в StringBuilder, остаётся прежним. */
public record RenderObservation(Expression at, RenderFormat format, ArgumentFacts facts,
                                BiFunction<Expression, RenderFormat, PrivateValue> retained,
                                Function<Expression, PrivateValue> snapshot) {
    public PrivateValue element(Expression value) {
        return retained.apply(value, format);
    }

    /** В стандартном режиме JSON ключи карты приводятся к строке. */
    public PrivateValue key(Expression value) {
        return retained.apply(value, RenderFormat.TEXT);
    }
}
