package ru.akvine.zond.rules.support.text;

import com.github.javaparser.Position;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.BuilderContents.Piece;

import java.util.ArrayList;
import java.util.List;

/** Привязывает числовую позицию или длину одной строки с константным смещением к границе фрагментов. */
public final class BuilderBounds {
    public static final long UNKNOWN = -1;
    private static final int MAX_STEPS = 8;
    private final ObjectCreationExpr builder;
    private final List<Piece> pieces;
    private final List<Measure> measures = new ArrayList<>();

    public record Measure(Position after, long length) {
    }

    public record Size(NameExpr string, long fixed) {
        public static Size constant(long value) {
            return value < 0 || value > Integer.MAX_VALUE ? null : new Size(null, value);
        }

        public Size plus(Size right) {
            if (right == null || string != null && right.string() != null || fixed + right.fixed() > Integer.MAX_VALUE) {
                return null;
            }
            return new Size(string == null ? right.string() : string, fixed + right.fixed());
        }
    }

    /** Позиция внутри фрагмента с известной длиной или непосредственно перед фрагментом. */
    public record Cut(int piece, long offset) {
        public static final Cut START = new Cut(0, 0);

        public boolean before(Cut other) {
            return piece < other.piece || piece == other.piece && offset < other.offset;
        }
    }

    public BuilderBounds(ObjectCreationExpr builder, List<Piece> pieces) {
        this.builder = builder;
        this.pieces = pieces;
    }

    public Cut end() {
        return new Cut(pieces.size(), 0);
    }

    public long length() {
        long sum = 0;
        for (Piece piece : pieces) {
            if (piece.length() < 0) {
                return UNKNOWN;
            }
            sum += piece.length();
        }
        return sum;
    }

    public void remember(Expression write) {
        if (write.getEnd().isPresent()) {
            measures.add(new Measure(write.getEnd().get(), length()));
        }
    }

    /** Учитывает состояние в момент чтения length(), включая фрагменты, удалённые позднее. */
    public long recorded(MethodCallExpr read) {
        if (read.getBegin().isPresent()) {
            Position at = read.getBegin().get();
            for (int i = measures.size() - 1; i >= 0; i--) {
                Measure measure = measures.get(i);
                if (measure.after().isBefore(at)) {
                    return measure.length();
                }
            }
        }
        return UNKNOWN;
    }

    public Size size(Expression argument, int depth) {
        if (depth >= MAX_STEPS) {
            return null;
        }
        Long constant = ConstantOperations.number(argument);
        if (constant != null) {
            return Size.constant(constant);
        }
        Expression source = LocalTypes.initialExpression(argument);
        if (LibrarySymbols.constantName(source).equals("MAX_VALUE")
                && LibrarySymbols.constantOwner(source, "java.lang.Integer")) {
            return Size.constant(Integer.MAX_VALUE);
        }
        if (source instanceof BinaryExpr plus && plus.getOperator() == BinaryExpr.Operator.PLUS) {
            Size left = size(plus.getLeft(), depth + 1);
            return left == null ? null : left.plus(size(plus.getRight(), depth + 1));
        }
        if (!(source instanceof MethodCallExpr call) || !call.getNameAsString().equals("length")
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression value = Nodes.unwrap(call.getScope().get());
        if (BuilderHistory.origin(value) == builder) {
            return Size.constant(recorded(call));
        }
        if (value instanceof NameExpr name && BuilderContents.string(value)) {
            return new Size(name, 0);
        }
        return null;
    }

    public Cut index(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty() && call.getScope().map(BuilderHistory::origin).orElse(null) == builder) {
            return end();
        }
        return locate(size(value, 0));
    }

    public Cut locate(Size size) {
        if (size == null) {
            return null;
        }
        long rest = size.fixed();
        NameExpr expected = size.string();
        if (rest == Integer.MAX_VALUE && expected == null) {
            return end();
        }
        for (int i = 0; i < pieces.size(); i++) {
            if (rest == 0 && expected == null) {
                return new Cut(i, 0);
            }
            Piece part = pieces.get(i);
            if (expected != null && part.complete() && part.value() instanceof NameExpr name && same(name, expected)) {
                expected = null;
                continue;
            }
            if (part.length() < 0) {
                return null;
            }
            if (rest < part.length()) {
                return expected == null ? new Cut(i, rest) : null;
            }
            rest -= part.length();
        }
        return expected == null ? end() : null;
    }

    public static boolean same(NameExpr written, NameExpr measured) {
        return LocalTypes.aliasReference(written) instanceof NameExpr first
                && LocalTypes.aliasReference(measured) instanceof NameExpr last && AssertedValues.sameValue(first, last);
    }
}
