package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Обратный разбор строк, построенных из чисел. Доказательство формата отделено от проверки диапазона. */
public final class NumericFormatting {
    private static final Set<String> INTEGRAL = Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long");
    private static final Set<String> DATES = Set.of("org.joda.time.DateTime", "org.joda.time.LocalDate",
            "java.time.LocalDate", "java.time.LocalDateTime", "java.time.OffsetDateTime", "java.time.ZonedDateTime");

    private NumericFormatting() {
    }

    /** Учитывает знак и разрядность представления. Например, toHexString(-1) даёт беззнаковое число. */
    public static boolean integralText(Expression value, MethodCallExpr parse, int radix) {
        if (!(value instanceof MethodCallExpr format) || format.getArguments().isEmpty()) {
            return false;
        }
        String method = format.getNameAsString();
        int base = switch (method) {
            case "toBinaryString" -> 2;
            case "toOctalString" -> 8;
            case "toHexString" -> 16;
            case "toString", "toUnsignedString" -> formatRadix(format);
            default -> -1;
        };
        if (base != radix || !method.equals("toString") && !method.equals("toUnsignedString")
                && format.getArguments().size() != 1) {
            return false;
        }
        boolean signed = method.equals("toString");
        int width;
        if (LibrarySymbols.on(format, "java.lang.Integer")) {
            width = Integer.SIZE;
        } else if (LibrarySymbols.on(format, "java.lang.Long")) {
            width = Long.SIZE;
        } else {
            return false;
        }
        return switch (NumberParsers.kind(parse)) {
            case "parseInt" -> signed && width <= Integer.SIZE;
            case "parseUnsignedInt" -> !signed && width <= Integer.SIZE;
            case "parseLong" -> signed || width < Long.SIZE;
            case "parseUnsignedLong" -> !signed;
            default -> false;
        };
    }

    public static int formatRadix(MethodCallExpr format) {
        if (format.getArguments().size() == 1) {
            return 10;
        }
        if (format.getArguments().size() != 2) {
            return -1;
        }
        Long base = ConstantOperations.number(format.getArgument(1));
        if (base == null) {
            return -1;
        }
        // При некорректном основании методы форматирования JDK используют десятичное представление.
        return base < Character.MIN_RADIX || base > Character.MAX_RADIX ? 10 : base.intValue();
    }

    public static boolean safe(Expression value, MethodCallExpr parse) {
        if (value instanceof BinaryExpr join && join.getOperator() == BinaryExpr.Operator.PLUS) {
            return NumericText.safeDigits(parse) == Integer.MAX_VALUE && decimal(join);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        int width = NumericText.safeDigits(parse);
        if (call.getNameAsString().equals("substring") && width >= 18) {
            return positivePrefix(call);
        }
        if (call.getNameAsString().equals("toString") && call.getArguments().isEmpty() && width >= 18) {
            return dateDigits(call);
        }
        if (call.getNameAsString().equals("toUnsignedString") && call.getArguments().size() == 1) {
            return MethodCalls.isStaticCallOn(call, "java.lang.Integer")
                    && (width >= 18 || NumberParsers.unsigned(parse))
                    || MethodCalls.isStaticCallOn(call, "java.lang.Long") && NumberParsers.unsigned(parse) && width == 19;
        }
        if (NumberParsers.unsigned(parse)) {
            return false;
        }
        if (call.getNameAsString().equals("valueOf") && call.getArguments().size() == 1
                && MethodCalls.isStaticCallOn(call, "java.lang.String")) {
            return switch (LocalTypes.typeOf(call.getArgument(0)).orElse("")) {
                case "byte" -> width >= 2;
                case "short" -> width >= 4;
                case "int" -> width >= 9;
                case "long" -> width >= 18;
                default -> false;
            };
        }
        if (call.getNameAsString().equals("toString") && call.getArguments().size() == 1) {
            return width >= 18 && MethodCalls.isStaticCallOn(call, "java.lang.Long")
                    || width >= 9 && MethodCalls.isStaticCallOn(call, "java.lang.Integer");
        }
        return false;
    }

    private static boolean decimal(BinaryExpr join) {
        if (!(Nodes.unwrap(join.getLeft()) instanceof BinaryExpr left) || left.getOperator() != BinaryExpr.Operator.PLUS
                || NumericText.literal(left.getRight()).filter("."::equals).isEmpty()
                || LocalTypes.typeOf(left.getLeft()).filter(INTEGRAL::contains).isEmpty()) {
            return false;
        }
        Expression fraction = NumericText.initial(join.getRight());
        if (fraction.isIntegerLiteralExpr()) {
            Long number = ConstantOperations.number(fraction);
            return number != null && number >= 0;
        }
        // Duration.toMillisPart() всегда возвращает остаток наносекунд, от 0 до 999.
        return fraction instanceof MethodCallExpr call && call.getNameAsString().equals("toMillisPart")
                && call.getArguments().isEmpty() && call.getScope().flatMap(LocalTypes::typeOf)
                .filter("Duration"::equals).isPresent() && imported(call, "java.time.Duration");
    }

    private static boolean positivePrefix(MethodCallExpr slice) {
        if (slice.getScope().isEmpty() || slice.getArguments().size() != 2
                || !Long.valueOf(0).equals(ConstantOperations.number(slice.getArgument(0)))
                || !(Nodes.unwrap(slice.getArgument(1)) instanceof BinaryExpr end)
                || end.getOperator() != BinaryExpr.Operator.MINUS
                || !(end.getLeft() instanceof MethodCallExpr length) || !length.getNameAsString().equals("length")
                || length.getScope().isEmpty()) {
            return false;
        }
        Long removed = ConstantOperations.number(end.getRight());
        Expression text = slice.getScope().get();
        Node variable = LocalTypes.findDeclaration(text).orElse(null);
        if (removed == null || removed < 1 || removed > 18 || variable == null
                || LocalTypes.findDeclaration(length.getScope().get()).orElse(null) != variable
                || !(NumericText.initial(text) instanceof MethodCallExpr conversion)
                || !conversion.getNameAsString().equals("toString") || conversion.getArguments().size() != 1
                || !MethodCalls.isStaticCallOn(conversion, "java.lang.Long")) {
            return false;
        }
        Node number = LocalTypes.findDeclaration(conversion.getArgument(0)).orElse(null);
        if (number == null || ConstantValues.isReassigned(number)) {
            return false;
        }
        long minimum = 1;
        for (long index = 0; index < removed; index++) {
            minimum *= 10;
        }
        long required = minimum;
        return Guards.isProven(slice, (test, truth) -> truth && test instanceof BinaryExpr comparison
                && LocalTypes.findDeclaration(comparison.getLeft()).orElse(null) == number
                && atLeast(comparison, required), assertion -> false);
    }

    private static boolean atLeast(BinaryExpr comparison, long required) {
        Long n = ConstantOperations.number(comparison.getRight());
        return n != null && (comparison.getOperator() == BinaryExpr.Operator.GREATER && n >= required - 1
                || comparison.getOperator() == BinaryExpr.Operator.GREATER_EQUALS && n >= required);
    }

    private static boolean dateDigits(MethodCallExpr text) {
        VariableDeclarator builder = text.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
        if (builder == null || !(builder.getInitializer().orElse(null) instanceof ObjectCreationExpr creation)
                || !creation.getType().getNameAsString().equals("StringBuilder") || !creation.getArguments().isEmpty()) {
            return false;
        }
        BlockStmt block = builder.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || text.findAncestor(BlockStmt.class).orElse(null) != block) {
            return false;
        }
        int width = 0;
        for (NameExpr use : block.findAll(NameExpr.class)) {
            if (!use.getNameAsString().equals(builder.getNameAsString())
                    || LocalTypes.findDeclaration(use).orElse(null) != builder) {
                continue;
            }
            if (use == text.getScope().orElse(null)) {
                return width > 0 && width <= 18;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr append)
                    || append.getScope().orElse(null) != use || !append.getNameAsString().equals("append")
                    || append.getArguments().size() != 1 || !(append.getParentNode().orElse(null) instanceof ExpressionStmt stmt)
                    || !directOrConditional(stmt, block, width > 0)) {
                return false;
            }
            int digits = datePart(append.getArgument(0), width == 0);
            if (digits == 0) {
                return false;
            }
            width += digits;
        }
        return false;
    }

    private static boolean directOrConditional(Statement statement, BlockStmt block, boolean nonempty) {
        Node parent = statement.getParentNode().orElse(null);
        if (parent == block) {
            return true;
        }
        if (nonempty && parent instanceof BlockStmt conditional) {
            return conditional.getParentNode().filter(IfStmt.class::isInstance)
                    .flatMap(Node::getParentNode).orElse(null) == block;
        }
        return false;
    }

    private static int datePart(Expression value, boolean first) {
        if (value.isStringLiteralExpr()) {
            String literal = value.asStringLiteralExpr().asString();
            return !literal.isEmpty() && literal.chars().allMatch(Character::isDigit) ? literal.length() : 0;
        }
        if (!(value instanceof MethodCallExpr part) || !part.getArguments().isEmpty() || part.getScope().isEmpty()) {
            return 0;
        }
        String type = LocalTypes.typeOf(part.getScope().get()).orElse("");
        if (DATES.stream().noneMatch(fqn -> fqn.endsWith("." + type) && imported(part, fqn))) {
            return 0;
        }
        return switch (part.getNameAsString()) {
            case "getYear" -> first ? 10 : 0;
            case "getMonthOfYear", "getMonthValue", "getDayOfMonth" -> 2;
            default -> 0;
        };
    }

    private static boolean imported(Node site, String fqn) {
        return site.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isStatic() && !item.isAsterisk() && item.getNameAsString().equals(fqn));
    }
}
