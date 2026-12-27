package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

/** У String индексы считаются в единицах UTF-16. Символ вне основной плоскости занимает в строке две позиции. */
public final class UnicodePositions {
    private static final CharacterBounds BMP = new CharacterBounds(Character.MIN_VALUE, Character.MAX_VALUE);

    private UnicodePositions() {
    }

    public static void inspect(Review scan) {
        scan.calls("charAt", "codePointAt", "codePointBefore", "substring", "subSequence").forEach(call -> {
            for (Expression position : call.getArguments()) {
                MethodCallExpr count = countOf(position);
                if (count != null && call.getScope().isPresent() && count.getScope().isPresent()
                        && TextValues.same(call.getScope().get(), count.getScope().get())
                        && !BMP.coversText(count, true)) {
                    scan.reportAt(call, "Число кодовых точек и индекс UTF-16 различаются, если в строке есть суррогатная пара."
                            + " Преобразуйте число кодовых точек в индекс через offsetByCodePoints");
                    break;
                }
            }
        });
    }

    private static MethodCallExpr countOf(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (value instanceof CastExpr cast && cast.getTypeAsString().equals("int")) {
            value = LocalTypes.initialExpression(cast.getExpression());
        } else if (value instanceof MethodCallExpr conversion && conversion.getArguments().size() == 1
                && conversion.getNameAsString().equals("toIntExact") && LibrarySymbols.qualified(conversion, "java.lang.Math")) {
            value = LocalTypes.initialExpression(conversion.getArgument(0));
        }
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return null;
        }
        if (call.getNameAsString().equals("count") && call.getArguments().isEmpty()
                && LocalTypes.initialExpression(call.getScope().get()) instanceof MethodCallExpr stream
                && stream.getNameAsString().equals("codePoints") && stream.getArguments().isEmpty()
                && CharacterValue.readsString(stream)) {
            return stream;
        }
        if (call.getNameAsString().equals("codePointCount") && call.getArguments().size() == 2
                && Long.valueOf(0).equals(ConstantOperations.number(call.getArgument(0)))
                && CharacterValue.readsString(call)) {
            return call;
        }
        return null;
    }

    public static void narrowing(Review scan) {
        for (SourceFile source : scan.context().sources()) {
            for (CastExpr cast : source.nodesOf(CastExpr.class)) {
                if (!cast.getTypeAsString().equals("char")) {
                    continue;
                }
                CharacterValue value = CharacterValue.identify(cast.getExpression());
                if (value != null && value.fullPoint() && !BMP.covers(cast, value)) {
                    scan.reportAt(cast, "Для кодовой точки выше U+FFFF приведение к char отбрасывает старшие биты."
                            + " Сохраните int, используйте Character.toChars или appendCodePoint");
                }
            }
        }
    }
}
