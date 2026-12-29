package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** DataSize хранит число байтов в long. Каждая следующая единица в 1024 раза больше предыдущей. */
public record DataSizeConversion(Expression source, long divisor, boolean approximate) {
    private static final String DATA_SIZE = "org.springframework.util.unit.DataSize";
    private static final Pattern SIZE = Pattern.compile("([+-]?[0-9]{1,19})(B|KB|MB|GB|TB)?");
    private static final IntegralRange UNKNOWN = IntegralRange.full(true);

    public static Optional<DataSizeConversion> of(MethodCallExpr conversion) {
        if (!conversion.getArguments().isEmpty() || conversion.getScope().isEmpty()) {
            return Optional.empty();
        }
        long divisor = unit(conversion.getNameAsString(), "to");
        if (divisor == 0 || Types.isDeclaredInProject(conversion)) {
            return Optional.empty();
        }
        Expression receiver = Nodes.unwrap(conversion.getScope().get());
        Expression source = LocalTypes.initialExpression(receiver);
        if (LibraryTypes.declared(receiver).filter(type -> LibraryTypes.isType(type, DATA_SIZE)).isPresent()) {
            return Optional.of(new DataSizeConversion(source, divisor, false));
        }
        if (source instanceof MethodCallExpr call) {
            if (factory(call)) {
                return Optional.of(new DataSizeConversion(source, divisor, false));
            }
            Optional<BytecodeContracts.DeclaredReturn> binary = BytecodeContracts.declaredReturn(call);
            if (binary.isPresent()) {
                return binary.filter(result -> result.type().equals(DATA_SIZE))
                        .map(result -> new DataSizeConversion(source, divisor, !result.exactLibrary()));
            }
        }
        return LibraryTypes.isType(receiver, DATA_SIZE)
                ? Optional.of(new DataSizeConversion(source, divisor, false)) : Optional.empty();
    }

    public static boolean factory(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getArguments().size() == 1 && (unit(name, "of") != 0 || name.equals("parse"))
                && LibrarySymbols.qualified(call, DATA_SIZE);
    }

    public static long unit(String method, String prefix) {
        if (!method.startsWith(prefix)) {
            return 0;
        }
        return switch (method.substring(prefix.length())) {
            case "Bytes" -> 1;
            case "Kilobytes" -> 1L << 10;
            case "Megabytes" -> 1L << 20;
            case "Gigabytes" -> 1L << 30;
            case "Terabytes" -> 1L << 40;
            default -> 0;
        };
    }

    public IntegralRange range(NarrowingRanges analysis) {
        IntegralRange bytes = bytes(analysis);
        return IntegralRange.of(bytes.min() / divisor, bytes.max() / divisor, true);
    }

    public IntegralRange bytes(NarrowingRanges analysis) {
        if (!(source instanceof MethodCallExpr call) || !factory(call)) {
            return UNKNOWN;
        }
        if (call.getNameAsString().equals("parse")) {
            return ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance)
                    .map(String.class::cast).map(DataSizeConversion::parse).orElse(UNKNOWN);
        }
        return scale(analysis.evaluate(call.getArgument(0)), unit(call.getNameAsString(), "of"));
    }

    public static IntegralRange parse(String text) {
        Matcher match = SIZE.matcher(text);
        if (!match.matches()) {
            return UNKNOWN;
        }
        long unit = switch (match.group(2) == null ? "B" : match.group(2)) {
            case "KB" -> 1L << 10;
            case "MB" -> 1L << 20;
            case "GB" -> 1L << 30;
            case "TB" -> 1L << 40;
            default -> 1;
        };
        try {
            return scale(IntegralRange.constant(Long.parseLong(match.group(1)), true), unit);
        } catch (NumberFormatException invalid) {
            return UNKNOWN;
        }
    }

    public static IntegralRange scale(IntegralRange value, long multiplier) {
        // Фабрики проверяют переполнение. До приведения доходят только представимые в байтах значения.
        long minimum = Math.max(value.min(), Long.MIN_VALUE / multiplier);
        long maximum = Math.min(value.max(), Long.MAX_VALUE / multiplier);
        if (minimum > maximum) {
            return IntegralRange.constant(0, true);
        }
        return IntegralRange.of(minimum * multiplier, maximum * multiplier, true);
    }
}
