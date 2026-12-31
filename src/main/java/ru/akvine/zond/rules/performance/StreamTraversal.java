package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.StreamCountTraversal;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.TraversalSource;

/** Оцениваем число прочитанных элементов исходной коллекции, а не размер результата. */
public final class StreamTraversal {
    private static final int MAX_STAGES = 48;
    private final int targetJava;
    private final Node sourceDeclaration;
    private boolean originalOrder = true;
    private boolean parallel;
    private boolean sized;
    private boolean sorted;
    private boolean oneToOne = true;
    private boolean shortPrefix;
    private boolean empty;
    private long skipped;

    public StreamTraversal(MethodCallExpr stream, int targetJava, MembershipSources.Repeated match) {
        this.targetJava = targetJava;
        this.sourceDeclaration = match == null ? null : match.origin().declaration();
        this.parallel = stream.getNameAsString().equals("parallelStream");
        if (targetJava == 0 || targetJava >= 9) {
            TraversalSource source = TraversalSource.origin(stream);
            sized = source != null && source.sized()
                    || match != null && TraversalSource.sized(match.origin().declaration());
        }
    }

    public static boolean isBounded(MethodCallExpr stream) {
        return isBounded(stream, 0, null);
    }

    public static boolean isBounded(MethodCallExpr stream, int targetJava, MembershipSources.Repeated match) {
        return new StreamTraversal(stream, targetJava, match).bounded(stream, match);
    }

    /** Если вспомогательный метод вернул Stream, продолжение цепочки находится на стороне вызова. */
    public boolean bounded(Expression current, MembershipSources.Repeated match) {
        int position = match == null ? 0 : match.path().size();
        for (int step = 0; step < MAX_STAGES; step++) {
            MethodCallExpr next = StreamDemand.nextCall(current);
            if (next == null) {
                if (position == 0 || !returned(current)) {
                    return empty || shortPrefix && !parallel;
                }
                current = match.path().get(--position);
                if (LazyPipeline.unconsumed(current, true, MAX_STAGES)) {
                    return true;
                }
                continue;
            }
            if (!TraversalSource.stage(next.getNameAsString())) {
                return boundedByTerminal(next.getNameAsString());
            }
            accept(next);
            current = next;
        }
        return false;
    }

    public static boolean returned(Expression value) {
        Node parent = value.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent instanceof ReturnStmt;
    }

    public boolean boundedByTerminal(String name) {
        if (name.equals("isParallel") || name.equals("close")) {
            return true;
        }
        if (name.equals("count") && sized && (!parallel || !sorted)) {
            return true;
        }
        if (parallel) {
            return false;
        }
        return empty || shortPrefix || oneToOne && (name.equals("findFirst") || name.equals("findAny"));
    }

    public void accept(MethodCallExpr stage) {
        String name = stage.getNameAsString();
        if (name.equals("parallel") || name.equals("sequential")) {
            parallel = name.equals("parallel");
        }
        if (name.equals("limit") && stage.getArguments().size() == 1) {
            long count = IterationBounds.nonNegative(stage.getArgument(0));
            empty |= count == 0 && !sorted;
            shortPrefix |= oneToOne && count >= 0 && IterationBounds.isSmallBound(skipped + count);
        }
        if (name.equals("skip") && stage.getArguments().size() == 1) {
            long count = IterationBounds.nonNegative(stage.getArgument(0));
            if (count < 0 || !IterationBounds.isSmallBound(skipped + count)) {
                oneToOne = false;
            } else {
                skipped += count;
            }
        }
        if (name.equals("sorted")) {
            boolean alreadySorted = stage.getArguments().isEmpty() && originalOrder
                    && (SortedPrefix.naturalTree(sourceDeclaration)
                    || stage.getScope().filter(scope -> SortedPrefix.knownOrdering(scope, stage)).isPresent());
            sorted |= !alreadySorted;
        }
        originalOrder &= !name.startsWith("map") && !name.startsWith("flatMap") && !name.equals("unordered");
        sized &= TraversalSource.keepsSize(name, targetJava);
        oneToOne &= !sorted && StreamCountTraversal.preserves(name);
    }
}
