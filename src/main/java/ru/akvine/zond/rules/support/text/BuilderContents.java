package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.text.BuilderBounds.Cut;
import ru.akvine.zond.rules.support.text.BuilderBounds.Size;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Последовательность фрагментов StringBuilder / StringBuffer. Сам текст не накапливается. */
public final class BuilderContents {
    private static final long UNKNOWN = -1;
    private final BuilderBounds bounds;
    private final List<Piece> pieces = new ArrayList<>();
    private boolean uncertain;

    public record Piece(Expression value, long length, boolean complete) {
        public Piece unknownLength() {
            return new Piece(value, UNKNOWN, false);
        }
    }

    public BuilderContents(ObjectCreationExpr builder) {
        this.bounds = new BuilderBounds(builder, pieces);
        if (builder.getArguments().size() == 1) {
            Expression input = builder.getArgument(0);
            if (!input.isIntegerLiteralExpr() && LocalTypes.typeOf(input).filter("int"::equals).isEmpty()) {
                pieces.add(new Piece(input, length(input), true));
            }
        }
        bounds.remember(builder);
    }

    public static long length(Expression value) {
        if (value.isCharLiteralExpr()) {
            return 1;
        }
        Object constant = ConstantValues.evaluate(value).orElse(null);
        return constant instanceof String text ? text.length() : UNKNOWN;
    }

    public TextSnapshot snapshot(List<MethodCallExpr> history, Expression observation, MethodCallExpr slice, boolean fixed) {
        for (MethodCallExpr call : history) {
            apply(call, !fixed && Branches.isConditionalBefore(call, observation));
            bounds.remember(call);
        }
        if (slice != null && !slice.getArguments().isEmpty()) {
            Cut start = bounds.index(slice.getArgument(0));
            Cut end = slice.getArguments().size() == 1 ? bounds.end() : bounds.index(slice.getArgument(1));
            if (start != null && end != null && !end.before(start)) {
                List<Piece> selected = between(start, end);
                pieces.clear();
                pieces.addAll(selected);
            }
        }
        List<Expression> inputs = pieces.stream().map(Piece::value).filter(value -> value != null).toList();
        return new TextSnapshot(inputs, uncertain);
    }

    public void apply(MethodCallExpr call, boolean conditional) {
        List<Expression> args = call.getArguments();
        String operation = call.getNameAsString();
        if (conditional) {
            uncertain = true;
            invalidateLengths();
        }
        if (operation.equals("reverse")) {
            if (!conditional) {
                Collections.reverse(pieces);
            }
            return;
        }
        if (args.isEmpty()) {
            return;
        }
        switch (operation) {
            case "append", "appendCodePoint", "insert" -> add(call, conditional);
            case "delete", "replace" -> {
                if (args.size() < 2) {
                    return;
                }
                Piece part = args.size() < 3 ? null : new Piece(args.get(2), length(args.get(2)), true);
                change(bounds.index(args.get(0)), bounds.index(args.get(1)), part, conditional);
            }
            case "deleteCharAt", "setCharAt" -> {
                Size index = bounds.size(args.getFirst(), 0);
                Cut from = bounds.locate(index);
                Cut to = index == null ? null : bounds.locate(index.plus(Size.constant(1)));
                Piece part = args.size() == 2 ? new Piece(args.get(1), 1, false) : null;
                change(from, to, part, conditional);
            }
            case "setLength" -> {
                if (!conditional) {
                    resize(args.getFirst());
                }
            }
            default -> invalidateLengths();
        }
    }

    public void add(MethodCallExpr call, boolean conditional) {
        List<Expression> args = call.getArguments();
        boolean insert = call.getNameAsString().equals("insert");
        int sourceIndex = insert ? 1 : 0;
        if (args.size() <= sourceIndex) {
            return;
        }
        Expression source = args.get(sourceIndex);
        long width = length(source);
        if (args.size() == sourceIndex + 3) {
            Long from = ConstantOperations.number(args.get(sourceIndex + 1));
            Long to = ConstantOperations.number(args.get(sourceIndex + 2));
            if (to == null || from == null) {
                width = UNKNOWN;
            } else if (charArray(source)) {
                width = to;
            } else if (string(source)) {
                width = to - from;
            } else {
                width = UNKNOWN;
            }
        }
        if (width == 0) {
            return;
        }
        boolean whole = !conditional && args.size() == sourceIndex + 1 && string(source);
        Piece part = new Piece(source, conditional ? UNKNOWN : width, whole);
        if (!insert) {
            pieces.add(part);
            return;
        }
        Cut position = bounds.index(args.getFirst());
        change(position, position, part, conditional);
    }

    public static boolean charArray(Expression value) {
        return LocalTypes.typeOf(value).filter("char[]"::equals).isPresent()
                || value instanceof MethodCallExpr call && call.getNameAsString().equals("toCharArray");
    }

    public static boolean string(Expression value) {
        return value.isStringLiteralExpr() || LocalTypes.typeOf(value).filter("String"::equals).isPresent();
    }

    public void resize(Expression size) {
        Size target = bounds.size(size, 0);
        Cut limit = bounds.locate(target);
        if (limit == null) {
            invalidateLengths();
            return;
        }
        List<Piece> kept = between(Cut.START, limit);
        pieces.clear();
        pieces.addAll(kept);
        long known = bounds.length();
        if (target.string() == null && known >= 0 && known < target.fixed()) {
            pieces.add(new Piece(null, target.fixed() - known, false));
        }
        if (limit.equals(Cut.START)) {
            uncertain = false;
        }
    }

    public void change(Cut start, Cut end, Piece part, boolean conditional) {
        if (conditional || start == null || end == null || end.before(start)) {
            invalidateLengths();
            if (part != null) {
                pieces.add(part.unknownLength());
            }
            return;
        }
        List<Piece> next = between(Cut.START, start);
        if (part != null && part.length() != 0) {
            next.add(part);
        }
        next.addAll(between(end, bounds.end()));
        if (start.equals(Cut.START) && end.equals(bounds.end())) {
            uncertain = false;
        }
        pieces.clear();
        pieces.addAll(next);
    }

    public List<Piece> between(Cut start, Cut end) {
        List<Piece> selected = new ArrayList<>();
        if (!start.before(end)) {
            return selected;
        }
        for (int i = start.piece(); i < pieces.size() && i <= end.piece(); i++) {
            Piece part = pieces.get(i);
            long from = i == start.piece() ? start.offset() : 0;
            long to = i == end.piece() ? end.offset() : part.length();
            if (from == 0 && to == part.length()) {
                selected.add(part);
            } else if (from < to) {
                selected.add(new Piece(part.value(), to - from, false));
            }
        }
        return selected;
    }

    public void invalidateLengths() {
        pieces.replaceAll(Piece::unknownLength);
    }
}
