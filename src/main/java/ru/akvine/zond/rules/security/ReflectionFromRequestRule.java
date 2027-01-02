package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractTaintRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Taint;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class ReflectionFromRequestRule extends AbstractTaintRule {
    private static final Set<String> REFLECTION_METHODS = Set.of(
            "forName", "loadClass", "getMethod", "getDeclaredMethod", "getField", "getDeclaredField");

    @Override
    public String code() {
        return RuleCodes.REFLECTION_FROM_REQUEST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет рефлексию по имени класса или метода, взятому из данных запроса";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile, Taint taint) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!REFLECTION_METHODS.contains(call.getNameAsString()) || call.getArguments().isEmpty()) {
                continue;
            }
            if (call.getNameAsString().equals("forName") && LibrarySymbols.on(call, "java.nio.charset.Charset")) {
                continue;
            }
            taint.findSource(call.getArgument(0)).ifPresent(source -> violations.add(violation(taint, sourceFile, call,
                    "Имя для '" + call.getNameAsString() + "' зависит от источника '" + source + "'. "
                            + "Проверьте, что поиск ограничен разрешёнными классами и членами класса.")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }
}
