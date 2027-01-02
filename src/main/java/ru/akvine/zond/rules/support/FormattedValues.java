package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LogBindings.Field;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** В java.util.Formatter явный номер, неявный номер и повтор предыдущего аргумента независимы. */
public final class FormattedValues {
    private static final Pattern DIRECTIVE = Pattern.compile(
            "%(?:(\\d{1,9})\\$)?([-#+ 0,(<]*)\\d*(?:\\.\\d+)?([tT]?)([a-zA-Z%])");
    private static final String LOCALE = "java.util.Locale";
    private static final Set<String> LOCALE_FACTORIES = Set.of("forLanguageTag", "getDefault", "of", "lookup");

    private FormattedValues() {
    }

    /** Подстановки могут быть пустыми. Литералы между ними остаются в каждом результате. */
    public static boolean hasLiteralText(String pattern) {
        return !DIRECTIVE.matcher(pattern).replaceAll("").isBlank();
    }

    public static Optional<List<Field>> string(MethodCallExpr method) {
        return string(method, MessageArguments.LOCAL);
    }

    public static Optional<List<Field>> string(MethodCallExpr method, MessageArguments context) {
        if (method.getNameAsString().equals("formatted") && method.getScope().isPresent()
                && LocalTypes.typeOf(method.getScope().get()).filter(type -> !type.equals("String")).isEmpty()) {
            return Optional.of(bind(method.getScope().get(), method.getArguments(), 0, context));
        }
        if (method.getNameAsString().equals("format") && MethodCalls.isStaticCallOn(method, "java.lang.String")) {
            return Optional.of(format(method.getArguments(), context));
        }
        return Optional.empty();
    }

    public static List<Field> format(List<Expression> args, MessageArguments context) {
        int start = args.size() > 1 && locale(args.getFirst()) ? 1 : 0;
        if (args.size() <= start) {
            return List.of();
        }
        return bind(args.get(start), args, start + 1, context);
    }

    public static boolean locale(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()) {
            return false;
        }
        if (LibrarySymbols.constantOwner(value, LOCALE)) {
            return true;
        }
        if (value instanceof MethodCallExpr call && LOCALE_FACTORIES.contains(call.getNameAsString())
                && LibrarySymbols.on(call, LOCALE)) {
            return true;
        }
        return LibraryTypes.isType(input, LOCALE);
    }

    public static List<Field> bind(Expression template, List<Expression> args, int from, MessageArguments context) {
        List<Field> displayed = new ArrayList<>();
        displayed.add(new Field("", template));
        String text = context.template(template).orElse(null);
        List<Expression> values = new ArrayList<>();
        boolean unknownArray = context.collect(args, from, values);
        if (text == null) {
            for (Expression value : values) {
                displayed.add(new Field("", value));
            }
            return displayed;
        }
        int implicit = 0;
        int previous = -1;
        int start = 0;
        Matcher token = DIRECTIVE.matcher(text);
        while (token.find()) {
            String type = token.group(4);
            if (token.group(3).isEmpty() && (type.equals("%") || type.equals("n"))) {
                start = token.end();
                continue;
            }
            if (!token.group(2).contains("<")) {
                previous = token.group(1) == null ? implicit++ : Integer.parseInt(token.group(1)) - 1;
            }
            boolean metadata = token.group(3).isEmpty()
                    && (type.equalsIgnoreCase("h") || type.equalsIgnoreCase("b"));
            int index = unknownArray ? 0 : previous;
            if (!metadata && index >= 0 && index < values.size()) {
                String label = text.substring(Math.max(start, token.start() - 96), token.start());
                displayed.add(new Field(label, values.get(index)));
            }
            start = token.end();
        }
        return displayed;
    }
}
