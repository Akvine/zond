package ru.akvine.zond.rules.support.time;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.body.VariableDeclarator;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Воссоздаёт только известные операции JDK. Неизвестная локаль для текстовых полей оставляет результат открытым. */
public final class KnownDateFormats {
    private static final String FORMATTER = "java.time.format.DateTimeFormatter";
    private static final int MAX_STEPS = 12;
    private static final int MAX_PATTERN = 96;
    private static final Map<String, DateTimeFormatter> STANDARD = Map.ofEntries(
            Map.entry("ISO_LOCAL_DATE", DateTimeFormatter.ISO_LOCAL_DATE),
            Map.entry("ISO_OFFSET_DATE", DateTimeFormatter.ISO_OFFSET_DATE),
            Map.entry("ISO_DATE", DateTimeFormatter.ISO_DATE),
            Map.entry("ISO_LOCAL_TIME", DateTimeFormatter.ISO_LOCAL_TIME),
            Map.entry("ISO_OFFSET_TIME", DateTimeFormatter.ISO_OFFSET_TIME),
            Map.entry("ISO_TIME", DateTimeFormatter.ISO_TIME),
            Map.entry("ISO_LOCAL_DATE_TIME", DateTimeFormatter.ISO_LOCAL_DATE_TIME),
            Map.entry("ISO_OFFSET_DATE_TIME", DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            Map.entry("ISO_ZONED_DATE_TIME", DateTimeFormatter.ISO_ZONED_DATE_TIME),
            Map.entry("ISO_DATE_TIME", DateTimeFormatter.ISO_DATE_TIME),
            Map.entry("ISO_ORDINAL_DATE", DateTimeFormatter.ISO_ORDINAL_DATE),
            Map.entry("ISO_WEEK_DATE", DateTimeFormatter.ISO_WEEK_DATE),
            Map.entry("ISO_INSTANT", DateTimeFormatter.ISO_INSTANT),
            Map.entry("BASIC_ISO_DATE", DateTimeFormatter.BASIC_ISO_DATE),
            Map.entry("RFC_1123_DATE_TIME", DateTimeFormatter.RFC_1123_DATE_TIME));
    private static final Map<String, Locale> LOCALES = Map.ofEntries(
            Map.entry("ROOT", Locale.ROOT), Map.entry("US", Locale.US), Map.entry("UK", Locale.UK),
            Map.entry("ENGLISH", Locale.ENGLISH), Map.entry("FRENCH", Locale.FRENCH), Map.entry("FRANCE", Locale.FRANCE),
            Map.entry("GERMAN", Locale.GERMAN), Map.entry("GERMANY", Locale.GERMANY), Map.entry("ITALIAN", Locale.ITALIAN),
            Map.entry("ITALY", Locale.ITALY), Map.entry("JAPAN", Locale.JAPAN), Map.entry("JAPANESE", Locale.JAPANESE));
    private static final Set<String> STYLES = Set.of("LENIENT", "SMART", "STRICT");

    private KnownDateFormats() {
    }

    public static DateTimeFormatter resolve(Expression input) {
        try {
            return resolve(input, null, 0);
        } catch (IllegalArgumentException | IllegalStateException invalidPattern) {
            // Отдельные правила описывают ошибку в шаблоне. Здесь нужен пригодный для разбора формат.
            return null;
        }
    }

    public static DateTimeFormatter resolve(Expression input, Locale override, int depth) {
        if (depth >= MAX_STEPS) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(Nodes.unwrap(input));
        if (LibrarySymbols.constantOwner(current, FORMATTER)) {
            DateTimeFormatter standard = STANDARD.get(LibrarySymbols.constantName(current));
            return standard == null || override == null ? standard : standard.withLocale(override);
        }
        if (current.isNameExpr() || current.isFieldAccessExpr()) {
            Expression initial = ConstantDeclarations.variable(current).filter(ConstantDeclarations::stable)
                    .flatMap(VariableDeclarator::getInitializer).orElse(null);
            return initial == null ? null : resolve(initial, override, depth + 1);
        }
        if (!(current instanceof MethodCallExpr call)) {
            return null;
        }
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (method.equals("ofPattern") && (count == 1 || count == 2) && LibrarySymbols.on(call, FORMATTER)) {
            Locale locale = count == 2 ? locale(call.getArgument(1)) : null;
            if (count == 2 && locale == null) {
                return null;
            }
            String pattern = TemporalTypes.literal(call.getArgument(0));
            Locale effective = override != null ? override : locale;
            return usable(pattern, effective) ? DateTimeFormatter.ofPattern(pattern, effective == null ? Locale.ROOT : effective) : null;
        }
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null) {
            return null;
        }
        if (method.equals("toFormatter") && count <= 1) {
            Locale locale = count == 1 ? locale(call.getArgument(0)) : null;
            if (count == 1 && locale == null) {
                return null;
            }
            return build(receiver, override != null ? override : locale);
        }
        if (count != 1) {
            return null;
        }
        Expression argument = call.getArgument(0);
        if (method.equals("withLocale")) {
            Locale specified = locale(argument);
            return specified == null ? null : resolve(receiver, override != null ? override : specified, depth + 1);
        }
        if (method.equals("withResolverStyle") && LibrarySymbols.constantOwner(argument, "java.time.format.ResolverStyle")
                && STYLES.contains(LibrarySymbols.constantName(argument))) {
            DateTimeFormatter base = resolve(receiver, override, depth + 1);
            return base == null ? null : base.withResolverStyle(ResolverStyle.valueOf(LibrarySymbols.constantName(argument)));
        }
        if (method.equals("withZone") && LibrarySymbols.constantOwner(argument, "java.time.ZoneOffset")
                && LibrarySymbols.constantName(argument).equals("UTC")) {
            DateTimeFormatter base = resolve(receiver, override, depth + 1);
            return base == null ? null : base.withZone(ZoneOffset.UTC);
        }
        return null;
    }

    public static DateTimeFormatter build(Expression input, Locale locale) {
        List<MethodCallExpr> operations = new ArrayList<>();
        Expression receiver = Nodes.unwrap(input);
        while (receiver instanceof MethodCallExpr step && step.getScope().isPresent() && operations.size() < MAX_STEPS) {
            operations.add(step);
            receiver = Nodes.unwrap(step.getScope().orElseThrow());
        }
        if (!(receiver instanceof ObjectCreationExpr created) || !created.getArguments().isEmpty()
                || !TemporalTypes.is(created, "java.time.format.DateTimeFormatterBuilder")) {
            return null;
        }
        int length = 0;
        DateTimeFormatterBuilder builder = new DateTimeFormatterBuilder();
        for (MethodCallExpr operation : operations.reversed()) {
            String method = operation.getNameAsString();
            if (method.equals("appendPattern") && operation.getArguments().size() == 1) {
                String pattern = TemporalTypes.literal(operation.getArgument(0));
                length += pattern.length();
                if (length > MAX_PATTERN || !usable(pattern, locale)) {
                    return null;
                }
                builder.appendPattern(pattern);
            } else if (operation.getArguments().isEmpty()) {
                switch (method) {
                    case "parseCaseInsensitive" -> builder.parseCaseInsensitive();
                    case "parseCaseSensitive" -> builder.parseCaseSensitive();
                    case "parseStrict" -> builder.parseStrict();
                    case "parseLenient" -> builder.parseLenient();
                    default -> {
                        return null;
                    }
                }
            } else {
                return null;
            }
        }
        return length == 0 ? null : builder.toFormatter(locale == null ? Locale.ROOT : locale);
    }

    public static boolean usable(String pattern, Locale locale) {
        if (pattern.isEmpty() || pattern.length() > MAX_PATTERN) {
            return false;
        }
        boolean quoted = false;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '\'') {
                quoted = !quoted;
            } else if (!quoted && locale == null && ("GEecaBzvOYwW".indexOf(current) >= 0
                    || pattern.startsWith("MMM", i) || pattern.startsWith("LLL", i)
                    || pattern.startsWith("QQQ", i) || pattern.startsWith("qqq", i))) {
                return false;
            }
        }
        return !quoted;
    }

    public static Locale locale(Expression input) {
        if (LibrarySymbols.constantOwner(input, "java.util.Locale")) {
            return LOCALES.get(LibrarySymbols.constantName(input));
        }
        Expression value = LocalTypes.initialExpression(input);
        if (value instanceof MethodCallExpr call && LibrarySymbols.on(call, "java.util.Locale")
                && call.getNameAsString().equals("forLanguageTag") && call.getArguments().size() == 1) {
            String tag = TemporalTypes.literal(call.getArgument(0));
            if (tag.length() <= 32 && !tag.isBlank()) {
                return Locale.forLanguageTag(tag);
            }
        }
        return null;
    }
}
