package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/** Содержимое ответа до выполнения конвертеров. Длину строкового тела без кодировки не предполагаем. */
public record ResponseContent(boolean present, Integer problem, Long bytes) {
    private static final String PROBLEM = "org.springframework.http.ProblemDetail";
    private static final int MAX_LITERAL = 32_768;
    public static final ResponseContent EMPTY = new ResponseContent(false, null, null);

    public static ResponseContent from(Expression body, ResponsePath path) {
        Expression value = path.initial(body);
        if (value.isNullLiteralExpr() || LocalTypes.typeOf(value).filter("Void"::equals).isPresent()) {
            return EMPTY;
        }
        Long length = byteLength(value);
        boolean present = !Long.valueOf(0).equals(length)
                && !(value.isStringLiteralExpr() && value.asStringLiteralExpr().asString().isEmpty());
        return new ResponseContent(present, problem(body, path), length);
    }

    public static Integer problem(Expression subject, ResponsePath path) {
        Expression expression = path.value(subject);
        Expression value = path.initial(expression);
        Integer status = null;
        if (value instanceof MethodCallExpr call && (call.getNameAsString().equals("forStatus")
                || call.getNameAsString().equals("forStatusAndDetail"))
                && !call.getArguments().isEmpty() && LibrarySymbols.qualified(call, PROBLEM)) {
            status = ResponseCodes.of(path.initial(call.getArgument(0)));
        } else if (value instanceof MethodCallExpr call) {
            ResponsePath.Returned resolved = path.delegate(call);
            if (resolved == null) {
                return null;
            }
            status = problem(resolved.expression(), resolved.path());
        } else if (!LibraryTypes.isType(expression, PROBLEM)) {
            return null;
        }
        if (expression instanceof NameExpr name && LocalTypes.stableLocal(name).isPresent()) {
            ResponseChanges changes = ResponseChanges.before(name, path);
            if (changes.uncertain()) {
                return null;
            }
            for (MethodCallExpr change : changes.calls()) {
                if (change.getNameAsString().equals("setStatus") && change.getArguments().size() == 1) {
                    status = ResponseCodes.of(path.initial(change.getArgument(0)));
                }
            }
        }
        return status;
    }

    public static Long byteLength(Expression expression) {
        if (expression instanceof ArrayCreationExpr array && array.getElementType().asString().equals("byte")
                && array.getLevels().size() == 1) {
            if (array.getInitializer().isPresent()) {
                return (long) array.getInitializer().get().getValues().size();
            }
            return array.getLevels().get(0).getDimension().map(ConstantOperations::number)
                    .filter(n -> n >= 0).orElse(null);
        }
        if (expression instanceof MethodCallExpr call && call.getNameAsString().equals("getBytes")
                && call.getArguments().size() == 1 && call.getScope().isPresent()) {
            String text = ConstantValues.evaluate(call.getScope().get())
                    .filter(String.class::isInstance).map(String.class::cast).orElse(null);
            if (text == null || text.length() > MAX_LITERAL) {
                return null;
            }
            Charset charset = encoding(call.getArgument(0));
            if (charset != null) {
                return (long) text.getBytes(charset).length;
            }
        }
        return null;
    }

    private static Charset encoding(Expression expression) {
        if (!LibrarySymbols.constantOwner(expression, "java.nio.charset.StandardCharsets")) {
            return null;
        }
        return switch (LibrarySymbols.constantName(expression)) {
            case "UTF_8" -> StandardCharsets.UTF_8;
            case "UTF_16" -> StandardCharsets.UTF_16;
            case "UTF_16LE" -> StandardCharsets.UTF_16LE;
            case "UTF_16BE" -> StandardCharsets.UTF_16BE;
            case "ISO_8859_1" -> StandardCharsets.ISO_8859_1;
            case "US_ASCII" -> StandardCharsets.US_ASCII;
            default -> null;
        };
    }
}
