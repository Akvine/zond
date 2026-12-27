package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractTaintRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.RegexArguments;
import ru.akvine.zond.rules.support.Taint;

import java.util.ArrayList;
import java.util.List;

@Component
public class RegexFromRequestRule extends AbstractTaintRule {
    @Override
    public String code() {
        return RuleCodes.REGEX_FROM_REQUEST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет регулярные выражения, шаблон которых приходит из данных запроса";
    }

    @Override
    protected List<Violation> check(SourceFile sourceFile, Taint taint) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!RegexArguments.firstIsPattern(call)) {
                continue;
            }
            // Pattern.quote(value) превращает значение в обычный текст - данные клиента через него не проходят
            taint.findSource(call.getArgument(0)).ifPresent(source -> violations.add(violation(taint, sourceFile, call,
                    "Шаблон регулярного выражения берется из данных клиента '" + source + "': выражением вроде"
                            + " (a+)+$ можно надолго занять поток (ReDoS); экранируйте значение через"
                            + " Pattern.quote(...) или не принимайте шаблон от клиента")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }
}
