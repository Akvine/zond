package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;

/** У replace первый аргумент служит для поиска. В результат попадают остаток исходной строки и подстановка. */
public final class TextReplacement {
    private static final Set<String> METHODS = Set.of("replace", "replaceFirst", "replaceAll");
    private static final Set<String> ENTIRE_TEXT = Set.of(".*", ".+", "^.*$", "^.+$", "[\\s\\S]*", "[\\s\\S]+",
            "(?s).*", "(?s).+", "(?s)^.*$", "(?s)^.+$");
    private static final Set<String> EVERY_CHARACTER = Set.of(".", "(?s).", "[\\s\\S]", "\\S", "\\S+");

    private TextReplacement() {
    }

    public static Optional<PrivateValue> result(MethodCallExpr method, Function<Expression, PrivateValue> evaluate) {
        String name = method.getNameAsString();
        if (!METHODS.contains(name) || method.getArguments().size() != 2 || method.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression receiver = Nodes.unwrap(method.getScope().get());
        if (!receiver.isStringLiteralExpr() && !receiver.isTextBlockLiteralExpr()
                && LocalTypes.typeOf(receiver).filter(type -> type.equals("String")).isEmpty()) {
            return Optional.empty();
        }
        Expression needle = method.getArgument(0);
        Expression replacement = method.getArgument(1);
        String pattern = LogBindings.text(needle).orElse("");
        Optional<String> replace = LogBindings.text(replacement);
        PrivateValue original = evaluate.apply(receiver);
        if (name.equals("replace") && TextDisclosure.same(receiver, needle)) {
            return Optional.of(evaluate.apply(replacement));
        }
        if (name.equals("replace") && !pattern.isEmpty()) {
            Optional<String> text = LogBindings.text(receiver);
            if (text.isPresent() && !text.get().contains(pattern)) {
                return Optional.of(original);
            }
            if (text.filter(pattern::equals).isPresent()) {
                return Optional.of(evaluate.apply(replacement));
            }
        }
        String normalized = ungroup(pattern);
        boolean whole = ENTIRE_TEXT.contains(normalized) && (name.equals("replaceAll")
                || normalized.startsWith("(?s)") || normalized.startsWith("[\\s\\S]"));
        boolean all = !name.equals("replace") && (whole
                || name.equals("replaceAll") && EVERY_CHARACTER.contains(normalized));
        boolean reference = replace.isEmpty() || replace.get().indexOf('$') >= 0;
        PrivateValue remainder = all && !reference ? SAFE : original;
        if (!all && !name.equals("replace") && replace.isPresent() && isMask(replace.get())) {
            remainder = remainder.tentative();
        }
        return Optional.of(remainder.or(evaluate.apply(replacement).indirect(!all)));
    }

    public static String ungroup(String pattern) {
        String prefix = pattern.startsWith("(?s)") ? "(?s)" : "";
        String body = pattern.substring(prefix.length());
        if (body.startsWith("(") && body.endsWith(")")) {
            int start = body.startsWith("(?:") ? 3 : 1;
            return prefix + body.substring(start, body.length() - 1);
        }
        return pattern;
    }

    public static boolean isMask(String value) {
        return !value.isEmpty() && value.chars().allMatch(c -> c == '*' || c == '#' || c == '•' || c == '…');
    }
}
