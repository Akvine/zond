package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.StreamCountTraversal;
import ru.akvine.zond.rules.support.StreamChains;

import java.util.List;
import java.util.Set;

/** Для count размер источника может заменить обход только до первой операции, меняющей число элементов. */
public final class PeekPipeline {
    private static final Set<String> SHORT_CIRCUIT = Set.of("findFirst", "findAny", "anyMatch", "allMatch", "noneMatch");

    private PeekPipeline() {
    }

    public static boolean matches(MethodCallExpr call, List<SourceFile> sources) {
        if (!call.getNameAsString().equals("peek") || call.getArguments().size() != 1
                || call.getScope().isEmpty() || ConstantValues.isUnreachable(call, null)) {
            return false;
        }
        return StreamReceivers.jdk(call, sources);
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
