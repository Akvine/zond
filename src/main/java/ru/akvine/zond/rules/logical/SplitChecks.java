package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.RegexArguments;
import ru.akvine.zond.rules.support.RegexFacts;

import java.util.Optional;

public record SplitChecks(char delimiter, long index, boolean keepTail, boolean required) {
    public static boolean proven(Node access, SplitOperation operation, long index, SplitSources sources) {
        if (operation.limit() == null || operation.delimiter() == null || operation.exceedsLimit(index) || index < 0) {
            return false;
        }
        MethodCallExpr split = operation.call();
        Expression text = operation.text();
        String literal = operation.delimiter().text();
        long needed = operation.separators(index);
        if (needed == 1 && literal.equals(".") && text instanceof MethodCallExpr call && decimalPart(call, split)) {
            return true;
        }
        SplitGuards guards = new SplitGuards(access, operation, index, sources);
        if (guards.proven()) {
            return true;
        }
        Node declared = LocalTypes.findDeclaration(text).orElse(null);
        if (literal.length() != 1 || !InclusiveArrayBound.stable(declared)) {
            return false;
        }
        boolean contains = Guards.isProven(access, (test, truth) -> guards.matches(test, truth, true), call -> false);
        SplitChecks test = new SplitChecks(literal.charAt(0), needed, operation.keepsTail(index), contains);
        return new FullMatchChecks(test::sufficient).proven(access, declared);
    }

    public static boolean decimalPart(MethodCallExpr text, MethodCallExpr split) {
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
