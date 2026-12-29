package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DecimalSizeChecks;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexFacts;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Optional;
import java.util.Set;

/** Текст, который можно проверить без запуска анализируемого приложения. */
public final class NumericText {
    public enum Result {
        VALID, INVALID, UNKNOWN, MAY_OVERFLOW
    }

    private static final Set<String> NON_DIGITS = Set.of("\\D", "\\D+", "[^\\d]", "[^\\d]+", "[^0-9]", "[^0-9]+");
    private static final Set<String> MATCHER_READS = Set.of("matches", "find", "lookingAt", "group", "groupCount",
            "start", "end", "hitEnd", "requireEnd", "pattern", "toMatchResult", "results");

    private NumericText() {
    }

    public static Result check(MethodCallExpr parse) {
        Expression argument = Nodes.unwrap(parse.getArgument(0));
        int count = parse.getArguments().size();
        String kind = NumberParsers.kind(parse);
        Long radix = count == 1 ? Long.valueOf(10) : ConstantOperations.number(parse.getArgument(count - 1));
        if (radix == null) {
            return Result.UNKNOWN;
        }
        if (count == 4) {
            String slice = NumericStrings.slice(parse);
            return slice == null ? Result.UNKNOWN : parseConstant(kind, slice, radix.intValue());
        }
        if (radix < Character.MIN_RADIX || radix > Character.MAX_RADIX) {
            return Result.INVALID;
        }
        Optional<String> text = literal(argument);
        if (text.isPresent()) {
            return parseConstant(kind, text.get(), radix.intValue());
        }
        if (kind.startsWith("decode")) {
            // Ведущий ноль выбирает восьмеричную систему, поэтому проверки десятичных цифр недостаточно.
            return Result.UNKNOWN;
        }
        Expression value = initial(argument);
        boolean integral = safeDigits(parse) != Integer.MAX_VALUE;
        if (integral) {
            Optional<String> padded = NumericPadding.constant(value);
            if (padded.isPresent()) {
                return parseConstant(kind, padded.get(), radix.intValue());
            }
            if (NumericPadding.safe(parse, value, radix) || NumericFormatting.integralText(value, parse, radix.intValue())
                    || RadixPattern.safe(parse, argument, radix.intValue())) {
                return Result.VALID;
            }
        }
        if (radix != 10) {
            return Result.UNKNOWN;
        }
        if (digitSlice(value, safeDigits(parse)) || NumericFormatting.safe(value, parse)
                || kind.equals("parseUnsignedLong") && unsignedWidth(argument, parse)
                || DecimalSizeChecks.decimalText(argument, parse, maximum(parse))) {
            return Result.VALID;
        }
        long group = groupMaximum(value);
        if (group >= 0 && (group < Long.MAX_VALUE && group <= maximum(parse) || !integral)) {
            return Result.VALID;
        }
        if (validated(argument, parse, integral) || group >= 0) {
            return !integral || lengthChecked(argument, parse, safeDigits(parse)) ? Result.VALID : Result.MAY_OVERFLOW;
        }
        return Result.UNKNOWN;
    }

    /** Формат задаёт сам парсер, а проверку ищем у фактического аргумента вызывающего метода. */
    public static boolean provenAt(MethodCallExpr parse, MethodCallExpr site, Expression actual) {
        NumberParsers.Contract contract = NumberParsers.contract(parse);
        if (contract == null || contract.begin() >= 0) {
            return false;
        }
        Optional<String> value = literal(actual);
        if (value.isPresent()) {
            return parseConstant(contract.kind(), value.get(), contract.radix()) == Result.VALID;
        }
        if (contract.kind().startsWith("decode")) {
            return false;
        }
        Expression source = LocalTypes.aliasReference(actual);
        return guardedArgument(parse, site, actual, contract.radix())
                || source != actual && guardedArgument(parse, site, source, contract.radix());
    }

    public static boolean guardedArgument(MethodCallExpr parse, MethodCallExpr site, Expression input, int radix) {
        boolean integer = safeDigits(parse) != Integer.MAX_VALUE;
        if (integer && RadixPattern.safeAt(parse, input, radix, site)) {
            return true;
        }
        if (radix != 10) {
            return false;
        }
        if (DecimalSizeChecks.decimalText(input, site, maximum(parse))) {
            return true;
        }
        if (!integer) {
            Node declared = LocalTypes.findDeclaration(input).orElse(null);
            if (declared != null && !ConstantValues.isReassigned(declared)
                    && new FullMatchChecks(NumericText::digitPattern, true).proven(site, declared)) {
                return true;
            }
        }
        return validated(input, site, integer) && (!integer || lengthChecked(input, site, safeDigits(parse)));
    }

    public static long maximum(MethodCallExpr parse) {
        return switch (NumberParsers.kind(parse)) {
            case "parseByte" -> Byte.MAX_VALUE;
            case "parseShort" -> Short.MAX_VALUE;
            case "parseInt" -> Integer.MAX_VALUE;
            case "parseUnsignedInt" -> Integer.toUnsignedLong(-1);
            default -> Long.MAX_VALUE;
        };
    }

    private static boolean lengthChecked(Expression value, MethodCallExpr parse, int width) {
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return false;
        }
        return Guards.isProven(parse, (check, truth) -> check instanceof BinaryExpr relation
                && (lengthLimit(relation.getLeft(), relation.getRight(), relation.getOperator(), truth, declared, width)
                || lengthLimit(relation.getRight(), relation.getLeft(), ShiftBounds.reverse(relation.getOperator()), truth, declared, width)),
                assertion -> false);
    }

    private static boolean lengthLimit(Expression left, Expression right, BinaryExpr.Operator operator,
                                       boolean truth, Node declared, int width) {
        if (!(Nodes.unwrap(left) instanceof MethodCallExpr length) || !length.getNameAsString().equals("length")
                || !length.getArguments().isEmpty() || length.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != declared) {
            return false;
        }
        Long limit = ConstantOperations.number(right);
        if (limit == null) {
            return false;
        }
        return switch (operator) {
            case LESS -> truth && limit <= width + 1;
            case LESS_EQUALS, EQUALS -> truth && limit <= width;
            case GREATER_EQUALS -> !truth && limit <= width + 1;
            case GREATER, NOT_EQUALS -> !truth && limit <= width;
            default -> false;
        };
    }

    public static int safeDigits(MethodCallExpr parse) {
        return switch (NumberParsers.kind(parse)) {
            case "parseByte" -> 2;
            case "parseShort" -> 4;
            case "parseInt", "parseUnsignedInt" -> 9;
            case "parseUnsignedLong" -> 19;
            case "parseLong" -> 18;
            default -> Integer.MAX_VALUE;
        };
    }

    public static Result checkAlternative(MethodCallExpr parse, String value) {
        int count = parse.getArguments().size();
        Long radix = count == 1 ? Long.valueOf(10) : ConstantOperations.number(parse.getArgument(count - 1));
        if (count == 4) {
            value = NumericStrings.slice(parse, value);
        }
        return value == null || radix == null ? Result.UNKNOWN : parseConstant(NumberParsers.kind(parse), value, radix.intValue());
    }

    public static Result parseConstant(String parser, String text, int radix) {
        try {
            switch (parser) {
                case "parseByte" -> Byte.parseByte(text, radix);
                case "parseShort" -> Short.parseShort(text, radix);
                case "parseInt" -> Integer.parseInt(text, radix);
                case "parseLong" -> Long.parseLong(text, radix);
                case "parseFloat" -> Float.parseFloat(text);
                case "parseDouble" -> Double.parseDouble(text);
                case "parseUnsignedInt" -> Integer.parseUnsignedInt(text, radix);
                case "parseUnsignedLong" -> Long.parseUnsignedLong(text, radix);
                case "decodeByte" -> Byte.decode(text);
                case "decodeShort" -> Short.decode(text);
                case "decodeInt" -> Integer.decode(text);
                case "decodeLong" -> Long.decode(text);
                default -> {
                    return Result.UNKNOWN;
                }
            }
            return Result.VALID;
        } catch (NumberFormatException invalid) {
            return Result.INVALID;
        }
    }

    public static Expression initial(Expression expression) {
        return LocalTypes.stableLocal(expression).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(expression);
    }

    public static Optional<String> literal(Expression argument) {
        return NumericStrings.value(argument);
    }

    // Короткий срез строки из цифр. Ошибку границ substring проверяет другое правило.
    private static boolean digitSlice(Expression value, int width) {
        if (!(value instanceof MethodCallExpr slice) || !slice.getNameAsString().equals("substring")
                || slice.getArguments().size() != 2 || slice.getScope().isEmpty()) {
            return false;
        }
        Long start = ConstantOperations.number(slice.getArgument(0));
        Long end = ConstantOperations.number(slice.getArgument(1));
        return start != null && end != null && start >= 0 && end > start && end - start <= width
                && onlyDigits(initial(slice.getScope().get()));
    }

    public static boolean onlyDigits(Expression value) {
        return value instanceof MethodCallExpr remove && remove.getNameAsString().equals("replaceAll")
                && remove.getArguments().size() == 2 && remove.getScope().flatMap(LocalTypes::typeOf)
                .filter("String"::equals).isPresent()
                && literal(remove.getArgument(0)).filter(NON_DIGITS::contains).isPresent()
                && literal(remove.getArgument(1)).filter(String::isEmpty).isPresent();
    }

    private static boolean unsignedWidth(Expression argument, MethodCallExpr parse) {
        Node declared = LocalTypes.findDeclaration(argument).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return false;
        }
        return Guards.guardedByBranch(parse, (check, truth) -> truth && check instanceof MethodCallExpr call
                && call.getScope().filter(scope -> same(scope, declared)).isPresent()
                && call.getNameAsString().equals("matches") && call.getArguments().size() == 1
                && literal(call.getArgument(0)).flatMap(pattern -> RegexFacts.analyze(pattern, '\0'))
                .filter(facts -> facts.digits() && facts.length() > 0 && facts.runs().longest() <= 19).isPresent());
    }

    private static boolean validated(Expression argument, MethodCallExpr parse, boolean integral) {
        if (!argument.isNameExpr()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(argument).orElse(null);
        if (declared == null || ConstantValues.isReassigned(declared)) {
            return false;
        }
        return Guards.isProven(parse, (check, truth) -> truth && check instanceof MethodCallExpr call
                && matchesDigits(call, declared, integral), assertion -> false);
    }

    private static boolean matchesDigits(MethodCallExpr call, Node declared, boolean integral) {
        // Commons Lang принимает и не-ASCII цифры. Парсеры float и double их не принимают.
        if (integral && call.getArguments().size() == 1 && same(call.getArgument(0), declared)) {
            if (call.getNameAsString().equals("isNumeric")
                    && MethodCalls.isStaticCallOn(call, "org.apache.commons.lang3.StringUtils")) {
                return true;
            }
            if (call.getNameAsString().equals("isDigits")
                    && MethodCalls.isStaticCallOn(call, "org.apache.commons.lang3.math.NumberUtils")) {
                return true;
            }
        }
        if (!call.getNameAsString().equals("matches") || call.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = call.getScope().get();
        if (call.getArguments().size() == 1 && same(receiver, declared)) {
            return literal(call.getArgument(0)).filter(NumericText::digitPattern).isPresent();
        }
        return call.getArguments().isEmpty() && receiver instanceof MethodCallExpr matcher
                && matcher.getArguments().size() == 1 && same(matcher.getArgument(0), declared)
                && pattern(matcher).filter(NumericText::digitPattern).isPresent();
    }

    private static boolean same(Expression name, Node declared) {
        return LocalTypes.findDeclaration(name).orElse(null) == declared;
    }

    private static long groupMaximum(Expression value) {
        if (!(value instanceof MethodCallExpr group) || !group.getNameAsString().equals("group")
                || group.getScope().isEmpty() || group.getArguments().size() != 1
                || !Long.valueOf(1).equals(ConstantOperations.number(group.getArgument(0)))) {
            return -1;
        }
        VariableDeclarator local = LocalTypes.stableLocal(group.getScope().get()).orElse(null);
        if (local == null || !(local.getInitializer().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr matcher)
                || !unchangedPattern(local)) {
            return -1;
        }
        return pattern(matcher).flatMap(regex -> RegexFacts.analyze(regex, '\0'))
                .map(RegexFacts.Facts::firstGroupMaximum).orElse(-1L);
    }

    /** Matcher.usePattern изменяет тот же объект. Учитываем и передачу ссылки стороннему коду. */
    private static boolean unchangedPattern(VariableDeclarator local) {
        BlockStmt block = local.findAncestor(BlockStmt.class).orElse(null);
        return block != null && block.findFirst(NameExpr.class, use ->
                use.getNameAsString().equals(local.getNameAsString()) && same(use, local)
                        && !readOnly(use)).isEmpty();
    }

    private static boolean readOnly(NameExpr use) {
        return use.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == use && MATCHER_READS.contains(call.getNameAsString());
    }

    private static Optional<String> pattern(MethodCallExpr matcher) {
        if (!matcher.getNameAsString().equals("matcher") || matcher.getArguments().size() != 1) {
            return Optional.empty();
        }
        return matcher.getScope().flatMap(FullMatchChecks::asciiPattern);
    }

    private static boolean digitPattern(String regex) {
        return RegexFacts.analyze(regex, '\0').filter(facts -> facts.digits() && facts.length() > 0).isPresent();
    }
}
