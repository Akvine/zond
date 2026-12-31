package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamChains;
import ru.akvine.zond.rules.support.TraversalSource;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Проверяет владельца операции. Классы проекта могут объявлять свои sorted(), peek() и stream(). */
public final class StreamReceivers {
    private static final Set<String> STREAMS = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");
    private static final Set<String> JDK_STREAMS = Set.of("java.util.stream.Stream", "java.util.stream.IntStream",
            "java.util.stream.LongStream", "java.util.stream.DoubleStream");

    private StreamReceivers() {
    }

    public static boolean startsAtStreamVariable(Expression receiver) {
        Expression input = receiver;
        for (int step = 0; step < 32; step++) {
            if (!(input instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || !TraversalSource.stage(call.getNameAsString())) {
                break;
            }
            input = Nodes.unwrap(call.getScope().get());
        }
        if (!input.isNameExpr() && !input.isFieldAccessExpr()) {
            return false;
        }
        return LibraryTypes.declared(input).filter(type -> {
            String name = LocalTypes.typeName(type);
            return STREAMS.contains(name) && LibraryTypes.compatible(type, "java.util.stream." + name);
        }).isPresent();
    }

    public static boolean jdk(MethodCallExpr call, List<SourceFile> sources) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        Boolean stream = Types.isKindOf(receiver, JDK_STREAMS).orElse(null);
        if (stream != null) {
            return stream;
        }
        if (!IterationBounds.isStream(receiver) && !startsAtStreamVariable(receiver)
                || CallGraph.of(sources).declarationOf(call).isPresent()) {
            return false;
        }
        if (receiver.isNameExpr()) {
            String type = LocalTypes.typeOf(receiver).orElse("");
            return STREAMS.contains(type) && LibraryTypes.compatible(receiver, type, "java.util.stream." + type);
        }
        for (MethodCallExpr step : StreamChains.callsBefore(call)) {
            Expression factory = step.getScope().orElse(null);
            if (factory != null && factory.isNameExpr() && STREAMS.contains(factory.asNameExpr().getNameAsString())) {
                String type = factory.asNameExpr().getNameAsString();
                return LibraryTypes.compatible(factory, type, "java.util.stream." + type);
            }
        }
        return true;
    }
}
