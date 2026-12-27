package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexArguments;
import ru.akvine.zond.rules.support.RegexFacts;
import ru.akvine.zond.rules.support.text.TextSearch;

import java.util.Optional;
import java.util.Set;

public record SplitChecks(char delimiter, long index, boolean keepTail, boolean required) {
    private static final Set<String> CONTAINS = Set.of("contains", "startsWith", "endsWith");

    public static boolean proven(MethodCallExpr split, long index) {
        if (!RegexArguments.firstIsPattern(split) || index < 0 || split.getScope().isEmpty()) {
            return false;
        }
        Long limit = split.getArguments().size() == 1 ? Long.valueOf(0) : ConstantOperations.number(split.getArgument(1));
        if (limit == null || limit > 0 && limit <= index) {
            return false;
        }
        Expression text = Nodes.unwrap(split.getScope().get());
        String pattern = string(split.getArgument(0)).orElse("");
        Character separator = separator(pattern);
        if (separator == null) {
            return false;
        }
        if (index == 1 && separator == '.' && text instanceof MethodCallExpr call && decimalPart(call, split)) {
            return true;
        }
        String fixed = string(text).orElse(null);
        if (fixed != null) {
            int length = fixed.length();
            if (limit == 0) {
                while (length > 0 && fixed.charAt(length - 1) == separator) {
                    length--;
                }
            }
            return length > 0 && fixed.substring(0, length).chars().filter(c -> c == separator).count() >= index;
        }
        Node declared = LocalTypes.findDeclaration(text).orElse(null);
        if (!InclusiveArrayBound.stable(declared)) {
            return false;
        }
        boolean contains = Guards.isProven(split, (condition, truth) -> {
            if (condition instanceof BinaryExpr comparison) {
                TextSearch found = TextSearch.successful(comparison, truth);
                return found != null && found.contains(text, separator);
            }
            return truth && condition instanceof MethodCallExpr call
                && CONTAINS.contains(call.getNameAsString()) && call.getArguments().size() == 1
                && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == declared
                && string(call.getArgument(0)).filter(value -> value.indexOf(separator) >= 0).isPresent();
        }, call -> false);
        if (contains && limit != 0 && index == 1) {
            return true;
        }
        SplitChecks test = new SplitChecks(separator, index, limit != 0, contains);
        return new FullMatchChecks(test::sufficient).proven(split, declared);
    }

    private static boolean decimalPart(MethodCallExpr text, MethodCallExpr split) {
        if (!text.getNameAsString().equals("toPlainString") || !text.getArguments().isEmpty()
                || text.getScope().filter(scope -> LibraryTypes.isType(scope, "java.math.BigDecimal")).isEmpty()) {
            return false;
        }
        Node number = text.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        return InclusiveArrayBound.stable(number) && Guards.isProven(split, (condition, truth) ->
                truth && condition instanceof MethodCallExpr contains && contains.getNameAsString().equals("contains")
                        && contains.getArguments().size() == 1 && string(contains.getArgument(0)).filter("."::equals).isPresent()
                        && contains.getScope().orElse(null) instanceof MethodCallExpr checked
                        && checked.getNameAsString().equals("toPlainString") && checked.getArguments().isEmpty()
                        && checked.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == number, call -> false);
    }

    public boolean sufficient(String pattern) {
        return RegexFacts.analyze(pattern, delimiter)
                .filter(facts -> (keepTail ? facts.separators() : facts.retained()) >= index
                        || required && !facts.canSeparate()).isPresent();
    }

    public static Optional<String> pattern(Expression receiver) {
        return FullMatchChecks.pattern(receiver);
    }

    public static Optional<String> string(Expression value) {
        return FullMatchChecks.string(value);
    }

    public static Character separator(String pattern) {
        return RegexArguments.separator(pattern);
    }
}
