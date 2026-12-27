package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Диапазон разрешённых кодов. Обе границы должны следовать из условий на этом пути выполнения. */
public record CharacterBounds(long low, long high) {
    private static final Pattern SIMPLE_CLASS = Pattern.compile(
            "\\^?(\\[[a-zA-Z0-9-]+]|\\\\d|\\\\p\\{ASCII})(?:[+*?]|\\{[0-9]+(?:,[0-9]*)?})?\\$?");
    private static final Set<String> SAME_ITEMS = Set.of("peek", "sorted", "skip", "limit", "distinct",
            "sequential", "parallel", "unordered", "filter");

    public boolean covers(Node site, CharacterValue value) {
        long maximum = value.fullPoint() ? Character.MAX_CODE_POINT : Character.MAX_VALUE;
        boolean lower = low <= 0 || proven(site, value, true);
        boolean upper = high >= maximum || proven(site, value, false);
        if (lower && upper) {
            return true;
        }
        return coversText(value.read(), value.fullPoint()) || filtered(site, value, lower, upper);
    }

    public boolean coversText(MethodCallExpr source, boolean fullPoint) {
        String fixed = source.getScope().flatMap(ConstantValues::evaluate)
                .filter(String.class::isInstance).map(String.class::cast).orElse(null);
        if (fixed != null) {
            return (fullPoint ? fixed.codePoints() : fixed.chars()).allMatch(n -> low <= n && n <= high);
        }
        Node declared = source.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        return InclusiveArrayBound.stable(declared) && new FullMatchChecks(this::matches, true).proven(source, declared);
    }

    private boolean matches(String pattern) {
        Matcher match = SIMPLE_CLASS.matcher(pattern);
        if (!match.matches()) {
            return false;
        }
        String alphabet = match.group(1);
        if (alphabet.equals("\\d")) {
            return low <= '0' && high >= '9';
        }
        if (alphabet.equals("\\p{ASCII}")) {
            return low <= 0 && high >= 127;
        }
        String items = alphabet.substring(1, alphabet.length() - 1);
        for (int i = 0; i < items.length(); i++) {
            char item = items.charAt(i);
            if (item == '-' && i > 0 && i < items.length() - 1
                    && items.charAt(i - 1) != '-' && items.charAt(i + 1) != '-') {
                if (i != 1 || items.length() != 3) {
                    return false;
                }
                continue;
            }
            if (item < low || item > high) {
                return false;
            }
        }
        return true;
    }

    private boolean proven(Node site, CharacterValue value, boolean lower) {
        return Guards.isProven(site, (test, truth) -> proves(value, test, truth, lower), call -> false);
    }

    private boolean filtered(Node site, CharacterValue value, boolean lower, boolean upper) {
        LambdaExpr consumer = site.findAncestor(LambdaExpr.class).orElse(null);
        if (consumer == null || consumer.getParameters().size() != 1
                || LocalTypes.findDeclaration(value.symbol()).orElse(null) != consumer.getParameter(0)
                || !(consumer.getParentNode().orElse(null) instanceof MethodCallExpr step)) {
            return false;
        }
        for (int depth = 0; depth < 12; depth++) {
            if (!(step.getScope().orElse(null) instanceof MethodCallExpr before)
                    || !SAME_ITEMS.contains(before.getNameAsString())) {
                break;
            }
            step = before;
            if (before.getNameAsString().equals("filter") && before.getArguments().size() == 1
                    && before.getArgument(0) instanceof LambdaExpr filter && filter.getParameters().size() == 1
                    && filter.getExpressionBody().isPresent()) {
                Expression body = filter.getExpressionBody().get();
                NameExpr subject = body.findFirst(NameExpr.class,
                        name -> LocalTypes.findDeclaration(name).orElse(null) == filter.getParameter(0)).orElse(null);
                if (subject != null) {
                    CharacterValue item = new CharacterValue(subject, value.read(), value.fullPoint());
                    lower |= Guards.implies(body, true, (test, truth) -> proves(item, test, truth, true));
                    upper |= Guards.implies(body, true, (test, truth) -> proves(item, test, truth, false));
                }
            }
        }
        return lower && upper;
    }

    private boolean proves(CharacterValue value, Expression test, boolean truth, boolean lower) {
        if (test instanceof MethodCallExpr call) {
            if (lower || high < Character.MAX_VALUE || call.getArguments().size() != 1
                    || !LibrarySymbols.qualified(call, "java.lang.Character") || !value.same(call.getArgument(0))) {
                return false;
            }
            return call.getNameAsString().equals(truth ? "isBmpCodePoint" : "isSupplementaryCodePoint");
        }
        if (!(test instanceof BinaryExpr comparison)) {
            return false;
        }
        BinaryExpr.Operator operator = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Expression other = comparison.getRight();
        if (!value.same(comparison.getLeft())) {
            if (!value.same(other)) {
                return false;
            }
            operator = ShiftBounds.reverse(operator);
            other = comparison.getLeft();
        }
        Long bound = limit(Nodes.unwrap(other));
        if (bound == null) {
            return false;
        }
        return switch (operator) {
            case GREATER -> lower && bound >= low - 1;
            case GREATER_EQUALS -> lower && bound >= low;
            case LESS -> !lower && bound <= high + 1;
            case LESS_EQUALS -> !lower && bound <= high;
            case EQUALS -> lower ? bound >= low : bound <= high;
            default -> false;
        };
    }

    private static Long limit(Expression bound) {
        if (bound instanceof FieldAccessExpr field && field.getScope().toString().equals("Character")
                && LocalTypes.findDeclaration(field.getScope()).isEmpty()
                && LibraryTypes.imported(bound, "java.lang.Character", "Character")) {
            return switch (field.getNameAsString()) {
                case "MAX_VALUE" -> (long) Character.MAX_VALUE;
                case "MIN_SUPPLEMENTARY_CODE_POINT" -> (long) Character.MIN_SUPPLEMENTARY_CODE_POINT;
                default -> null;
            };
        }
        return ConstantOperations.number(bound);
    }
}
