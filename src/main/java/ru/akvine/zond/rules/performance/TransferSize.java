package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamSources.Kind;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.Set;

/** Различаем перегрузки для одного значения, целого массива и диапазона с явной длиной. */
public final class TransferSize {
    private static final Set<String> INTEGERS = Set.of(
            "byte", "short", "int", "char", "Byte", "Short", "Integer", "Character");
    private static final Set<String> SINGLE_READS = Set.of("readByte", "readUnsignedByte", "readBoolean");

    private TransferSize() {
    }

    public static boolean candidate(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        int count = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "read" -> count == 0 || count == 1 || count == 3;
            case "write", "readNBytes", "readFully" -> count == 1 || count == 3;
            case "writeByte", "writeBoolean" -> count == 1;
            default -> count == 0 && SINGLE_READS.contains(call.getNameAsString());
        };
    }

    public static boolean writing(MethodCallExpr call) {
        return call.getNameAsString().startsWith("write");
    }

    public static boolean single(MethodCallExpr call, Kind kind, LocalDefinitions definitions) {
        if (!kind.accepts(writing(call))) {
            return false;
        }
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (kind == Kind.CHANNEL) {
            return count == 1 && (method.equals("read") || method.equals("write"))
                    && ChannelWindow.single(call, definitions);
        }
        if (count == 0) {
            return method.equals("read") || kind == Kind.RANDOM;
        }
        if (method.equals("writeByte") || method.equals("writeBoolean")) {
            return kind == Kind.RANDOM;
        }
        if (count == 3) {
            return number(call.getArgument(2), definitions) == 1;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (method.equals("readNBytes")) {
            return number(argument, definitions) == 1;
        }
        if (method.equals("write")) {
            if (argument.isIntegerLiteralExpr() || argument.isCharLiteralExpr()
                    || LocalTypes.typeOf(argument).filter(INTEGERS::contains).isPresent()) {
                return true;
            }
            if (kind.text() && argument.isStringLiteralExpr()) {
                return argument.asStringLiteralExpr().asString().length() == 1;
            }
        }
        return length(argument, definitions) == 1;
    }

    public static int number(Expression input, LocalDefinitions definitions) {
        long value = ValueOrigins.number(definitions.source(input));
        return value >= 0 && value <= Integer.MAX_VALUE ? (int) value : -1;
    }

    public static int length(Expression argument, LocalDefinitions definitions) {
        Expression value = definitions.source(argument);
        for (int step = 0; value.isCastExpr() && step < 8; step++) {
            value = definitions.source(value.asCastExpr().getExpression());
        }
        if (value.isArrayInitializerExpr()) {
            return value.asArrayInitializerExpr().getValues().size();
        }
        if (value instanceof ArrayCreationExpr array && array.getLevels().size() == 1) {
            if (array.getInitializer().isPresent()) {
                return array.getInitializer().get().getValues().size();
            }
            return array.getLevels().get(0).getDimension()
                    .map(size -> number(size, definitions)).orElse(-1);
        }
        return -1;
    }
}
