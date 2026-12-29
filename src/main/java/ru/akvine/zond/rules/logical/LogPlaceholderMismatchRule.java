package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.LogThrowable;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class LogPlaceholderMismatchRule extends AbstractRule {
    // Исключение в конце списка аргументов узнаем по типу, а если тип определить не удалось - по имени
    private static final Set<String> THROWABLE = Set.of("Throwable");

    // err -> log.error("error", err) в subscribe(...), ioEx, rootCause: тип параметра лямбды в коде не записан
    private static final Pattern EXCEPTION_NAME = Pattern.compile(
            "^(?i:e|e\\d|ee|ex|exc|exp|err|t|th|thr|cause|error|failure|throwable|problem)$"
                    + "|.*(?i:exception|error|throwable)$|.*[a-z](Ex|Err|Cause|Failure)$");
    private static final Pattern EXCEPTION_TYPE = Pattern.compile(".*(Exception|Error|Throwable)$");
    // ErrorHandler.findMostSpecificException(e), signal.failure(), Exceptions.unwrap(t), e.getCause()
    private static final Pattern EXCEPTION_METHOD = Pattern.compile(
            ".*(Exception|Throwable|Cause|Failure)$|failure|cause|unwrap|getError|getMostSpecificCause");

    @Override
    public String code() {
        return RuleCodes.LOG_PLACEHOLDER_MISMATCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы логгера, где число {} не совпадает с числом аргументов";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            LogBindings log = LogBindings.of(call).orElse(null);
            if (log == null || differentFormat(call)) {
                continue;
            }
            List<LogBindings> choices = log.choices();
            Violation mismatch = null;
            int invalid = 0;
            for (LogBindings branch : choices) {
                Violation issue = checkTemplate(sourceFile, call, branch, choices.size() > 1);
                if (issue != null) {
                    if (mismatch == null) {
                        mismatch = issue;
                    }
                    invalid++;
                }
            }
            if (mismatch != null) {
                violations.add(invalid == choices.size() ? mismatch : mismatch.withConfidence(Confidence.SUSPICION));
            }
        }
        return violations;
    }

    public Violation checkTemplate(SourceFile source, MethodCallExpr call, LogBindings log, boolean branched) {
        if (log.spreadUnknown() || log.message() == null) {
            return null;
        }
        Optional<String> message = LogBindings.text(log.message());
        if (message.isEmpty()) {
            return null;
        }
        int placeholders = Loggers.placeholders(message.get());
        int arguments = argumentCount(call, log, placeholders);
        if (placeholders == arguments) {
            return null;
        }
        if (placeholders == arguments + 1 && conditional(call, log)) {
            return violation(source, call,
                    "Если getCause() вернёт исключение, SLF4J вынесет его из аргументов в стек. "
                            + "В сообщении останется незаполненная подстановка {}.")
                    .withConfidence(Confidence.SUSPICION);
        }
        String prefix = branched ? "На одном из путей в сообщении " : "В сообщении ";
        String reason = placeholders > arguments ? "Лишние {} останутся в тексте." : "Лишние аргументы не попадут в лог.";
        return violation(source, call, prefix + placeholders + " подстановок {}, а аргументов " + arguments
                + ". " + reason + " Согласуйте шаблон с аргументами.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public boolean differentFormat(MethodCallExpr call) {
        return call.getScope().flatMap(LibraryTypes::declared).filter(type ->
                LibraryTypes.isType(type, "java.util.logging.Logger")
                        || LibraryTypes.isType(type, "org.apache.commons.logging.Log")).isPresent();
    }

    public boolean conditional(MethodCallExpr call, LogBindings log) {
        return log.slf4j() && log.cause() != null && !log.arguments().isEmpty()
                && call.getArguments().stream().anyMatch(input -> input == log.cause())
                && LogThrowable.role(log.cause()) == LogThrowable.Role.POSSIBLE_CAUSE;
    }

    public int argumentCount(MethodCallExpr call, LogBindings log, int placeholders) {
        int count = log.arguments().size();
        if (log.cause() != null) {
            // Для неизвестной реализации не предполагаем, что занятый подстановкой Throwable будет вынесен из текста.
            return !log.slf4j() && placeholders == count + 1 ? count + 1 : count;
        }
        if (count > 0) {
            Expression last = log.arguments().getLast();
            if ((count > placeholders && isException(last, call) || knownSlf4jThrowable(call, last))
                    && LogThrowable.role(last) != LogThrowable.Role.NULL) {
                return count - 1;
            }
        }
        return count;
    }

    public boolean knownSlf4jThrowable(MethodCallExpr call, Expression argument) {
        if (!argument.isNameExpr() || call.getScope().isEmpty()) {
            return false;
        }
        String name = argument.asNameExpr().getNameAsString();
        if (call.findAncestor(CatchClause.class)
                .filter(clause -> clause.getParameter().getNameAsString().equals(name)).isEmpty()) {
            return false;
        }
        return Loggers.isSlf4j(call);
    }

    // Переменная блока catch, выражение с типом исключения либо имя, похожее на исключение
    public boolean isException(Expression argument, MethodCallExpr call) {
        Optional<Boolean> byType = Types.isKindOf(argument, THROWABLE);
        if (byType.isPresent()) {
            return byType.get();
        }
        // NonTransientDataAccessException dve: класс библиотеки решателю типов неизвестен, но объявлен в коде
        if (LocalTypes.typeOf(argument).filter(type -> EXCEPTION_TYPE.matcher(type).matches()).isPresent()) {
            return true;
        }
        // ErrorHandler.findMostSpecificException(e), result.getException(), e.getCause()
        if (argument.isMethodCallExpr()) {
            return EXCEPTION_METHOD.matcher(argument.asMethodCallExpr().getNameAsString()).matches();
        }
        if (!argument.isNameExpr()) {
            return false;
        }
        String name = argument.asNameExpr().getNameAsString();
        Node current = call.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof CatchClause clause && clause.getParameter().getNameAsString().equals(name)) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        if (LocalTypes.typeOf(argument).filter(type -> type.equals("String") || type.equals("CharSequence")).isPresent()) {
            return false;
        }
        if (EXCEPTION_NAME.matcher(name).matches()) {
            return true;
        }
        // var unwrapped = Exceptions.unwrap(t); log.error("Failed to backup", unwrapped)
        return LocalTypes.findInitializer(argument)
                .map(Nodes::unwrap)
                .filter(initializer -> initializer.isMethodCallExpr()
                        && EXCEPTION_METHOD.matcher(initializer.asMethodCallExpr().getNameAsString()).matches())
                .isPresent();
    }
}
