package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import lombok.experimental.UtilityClass;

import java.util.Set;
import java.util.regex.Pattern;

@UtilityClass
public class Loggers {
    private final static Set<String> LEVELS = Set.of("trace", "debug", "info", "warn", "error");

    // Уровни, которые обычно включены в рабочей среде
    private final static Set<String> ENABLED_LEVELS = Set.of("info", "warn", "error");

    // Интерфейсы логгеров: slf4j, log4j, java.util.logging, commons-logging
    private final static Set<String> LOGGER_TYPES = Set.of("Logger", "Log");

    // Если тип неизвестен (поле log от @Slf4j появляется только при компиляции), логгер узнаем по имени:
    // log, logger, LOG, LOGGER, auditLogger
    private final static Pattern LOGGER_NAME = Pattern.compile("^(log|logger|LOG|LOGGER)$|.*(Logger|Log)$");

    /**
     * @return true для вызова вида log.info(...)
     */
    public boolean isLogCall(MethodCallExpr call) {
        return LEVELS.contains(call.getNameAsString()) && call.getScope().filter(Loggers::isLogger).isPresent();
    }

    public boolean isSlf4j(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return false;
        }
        if (LocalTypes.findDeclaration(scope).isPresent()) {
            return LibraryTypes.isType(scope, "org.slf4j.Logger");
        }
        // Lombok позволяет изменить имя поля через lombok.log.fieldName.
        return scope.isNameExpr() && LOGGER_NAME.matcher(scope.asNameExpr().getNameAsString()).matches()
                && call.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> Annotations.has(type, "Slf4j")).isPresent();
    }

    public int placeholders(String message) {
        int count = 0;
        for (int index = message.indexOf("{}"); index >= 0; index = message.indexOf("{}", index + 2)) {
            if (index == 0 || message.charAt(index - 1) != '\\'
                    || index > 1 && message.charAt(index - 2) == '\\') {
                count++;
            }
        }
        return count;
    }

    public boolean isEnabledLevel(MethodCallExpr call) {
        return ENABLED_LEVELS.contains(call.getNameAsString());
    }

    private boolean isLogger(Expression scope) {
        return Types.matches(scope, LOGGER_TYPES::contains)
                .orElseGet(() -> LOGGER_NAME.matcher(MethodCalls.receiverName(scope)).matches());
    }
}
