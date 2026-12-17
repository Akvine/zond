package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.Optional;
import ru.akvine.zond.enums.Confidence;

/** Проверка индекса по диапазону, когда символьный анализ не установил его допустимость. */
public final class IndexBounds {
    // После i < data.length неизвестная длина даёт верхнюю границу Integer.MAX_VALUE - 1.
    // Это не свидетельство выхода за пределы массива.
    private static final long UNBOUNDED_FROM = FlowValue.MAX / 2;
    private static final IntegralRange BYTE = IntegralRange.type("byte");
    private static final IntegralRange SHORT = IntegralRange.type("short");
    private static final IntegralRange CHAR = IntegralRange.type("char");

    private IndexBounds() {
    }

    /** @param length длина массива или списка либо FlowValue.NO_LENGTH для неизвестной длины */
    public static Optional<FlowAnalysis.Finding> violation(FlowValue index, long length, Node place) {
        if (!index.numeric()) {
            return Optional.empty();
        }
        IntegralRange range = index.range();
        if (range.max() < 0) {
            return confirmed(place, "Индекс здесь всегда отрицательный (" + range
                    + "): обращение завершится исключением");
        }
        if (SearchIndex.isUnchecked(index, place)) {
            return warning(place, "Индекс - результат поиска (indexOf), а он равен -1, когда ничего не найдено:"
                    + " обращение завершится исключением; сначала проверьте, что индекс не отрицательный");
        }
        if (length == FlowValue.NO_LENGTH) {
            return Optional.empty();
        }
        String subject = place instanceof MethodCallExpr ? "списка" : "массива";
        if (!hasValidIndex(range, length)) {
            return confirmed(place, "Индекс " + range + " выходит за границы " + subject + " длины " + length);
        }
        if (range.max() >= length && range.max() < UNBOUNDED_FROM
                && !range.equals(BYTE) && !range.equals(SHORT) && !range.equals(CHAR)) {
            return warning(place, "Индекс может достигать " + range.max() + ", а длина " + subject + " - " + length
                    + ": допустимы индексы от 0 до " + (length - 1)
                    + "; проверьте границу, обычно это <= вместо <");
        }
        return Optional.empty();
    }

    // x != 0 может оставлять два отрезка по разные стороны единственного допустимого индекса.
    // Сравниваем сами отрезки с границами без создания IntegralRange для каждого обращения.
    public static boolean hasValidIndex(IntegralRange range, long length) {
        if (length == 0) {
            return false;
        }
        if (length < 0 || length - 1 > Integer.MAX_VALUE) {
            return range.overlaps(IntegralRange.full(false));
        }
        for (IntegralRange.Span span : range.spans()) {
            if (span.low() < length && span.high() >= 0) {
                return true;
            }
        }
        return false;
    }

    public static Optional<FlowAnalysis.Finding> confirmed(Node place, String message) {
        return Optional.of(new FlowAnalysis.Finding(
                FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS, place, message, Confidence.CONFIRMED));
    }

    public static Optional<FlowAnalysis.Finding> warning(Node place, String message) {
        return Optional.of(new FlowAnalysis.Finding(FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS, place, message));
    }
}
