package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamCountTraversal;
import ru.akvine.zond.rules.support.StreamChains;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Для count размер источника может заменить обход только до первой операции, меняющей число элементов. */
public final class PeekPipeline {
    private static final Set<String> STREAMS = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");
    private static final Set<String> JDK_STREAMS = Set.of("java.util.stream.Stream", "java.util.stream.IntStream",
            "java.util.stream.LongStream", "java.util.stream.DoubleStream");
    private static final Set<String> SHORT_CIRCUIT = Set.of("findFirst", "findAny", "anyMatch", "allMatch", "noneMatch");

    private PeekPipeline() {
    }

    public static boolean matches(MethodCallExpr call, List<SourceFile> sources) {
        if (!call.getNameAsString().equals("peek") || call.getArguments().size() != 1
                || call.getScope().isEmpty() || ConstantValues.isUnreachable(call, null)) {
            return false;
        }
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        Boolean stream = Types.isKindOf(receiver, JDK_STREAMS).orElse(null);
        if (stream != null) {
            return stream;
        }
        if (!IterationBounds.isStream(receiver) || CallGraph.of(sources).declarationOf(call).isPresent()) {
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

    public static String consequence(MethodCallExpr call) {
        List<MethodCallExpr> next = StreamChains.callsAfter(call);
        boolean sized = StreamCountTraversal.keepsSize(call);
        boolean limited = false;
        for (MethodCallExpr stage : next) {
            String name = stage.getNameAsString();
            if (name.equals("count")) {
                if (sized) {
                    return "count() может получить размер потока без выполнения peek().";
                }
                if (!limited) {
                    return "Подсчёт элементов совмещён с изменением состояния.";
                }
                break;
            }
            if (SHORT_CIRCUIT.contains(name)) {
                return name + "() может завершить обход до обработки всех элементов.";
            }
            limited |= name.equals("limit") || name.equals("takeWhile");
            sized &= StreamCountTraversal.preserves(name);
        }
        if (limited) {
            return "Поток после peek() ограничен. Часть элементов может остаться без обработки.";
        }
        return "При изменении порядка или объёма обхода изменится и результат этого действия.";
    }
}
