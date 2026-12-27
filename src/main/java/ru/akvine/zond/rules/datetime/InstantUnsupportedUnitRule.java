package ru.akvine.zond.rules.datetime;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.time.TemporalContracts;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class InstantUnsupportedUnitRule extends AbstractRule {
    private static final Set<String> ARITHMETIC_METHODS = Set.of("plus", "minus", "until", "truncatedTo");

    @Override
    public String code() {
        return RuleCodes.INSTANT_UNSUPPORTED_UNIT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет арифметику над Instant в неделях, месяцах и годах";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!ARITHMETIC_METHODS.contains(call.getNameAsString())) {
                continue;
            }
            ChronoUnit unit = TemporalContracts.unsupportedInstant(call);
            if (unit != null) {
                violations.add(violation(sourceFile, call, "Instant не поддерживает единицу " + unit.name()
                        + ". Вызов завершится UnsupportedTemporalTypeException. Для календарного расчёта"
                        + " используйте ZonedDateTime в нужном часовом поясе"));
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
        return ErrorType.DATE_AND_TIME;
    }
}
