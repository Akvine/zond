package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CollectionKinds;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.SharedState;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Повторные get одной записи. Нужен прежний результат чтения, включая сохраненный null. */
@Component
public final class RepeatedMapReadRule extends AbstractRule {
    private static final int MAX_RECENT = 24;

    public record Access(MethodCallExpr site, boolean presence, boolean reported) {
    }

    @Override
    public String code() {
        return RuleCodes.REPEATED_MAP_READ_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное чтение одного ключа из Map без изменения карты и аргумента";
    }

    @Override
    public List<Violation> check(SourceFile file) {
        Map<Node, List<MethodCallExpr>> byMap = new IdentityHashMap<>();
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            boolean presence = call.getNameAsString().equals("containsKey") || call.getNameAsString().equals("contains");
            if (!(presence && call.getArguments().size() == 1) && !MapIterationReads.read(call)) {
                continue;
            }
            Expression map = MapProbe.receiver(call);
            if (map != null && (map.isNameExpr() || map.isFieldAccessExpr())) {
                LocalTypes.aliasRoot(map).ifPresent(root -> byMap.computeIfAbsent(root, unused -> new ArrayList<>()).add(call));
            }
        }
        List<Violation> result = new ArrayList<>();
        for (List<MethodCallExpr> accesses : byMap.values()) {
            if (accesses.size() > 1 && MapProbe.plainMap(MapProbe.receiver(accesses.getFirst()))) {
                inspect(file, accesses, result);
            }
        }
        result.sort(Comparator.comparingInt(Violation::line));
        return result;
    }

    public void inspect(SourceFile file, List<MethodCallExpr> accesses, List<Violation> result) {
        accesses.sort(Comparator.comparing(call -> call.getEnd().orElseThrow()));
        Map<Node, Deque<Access>> groups = new IdentityHashMap<>();
        for (MethodCallExpr call : accesses) {
            Node boundary = SharedState.execution(call);
            if (boundary == null || TestClasses.isInside(call) || ConstantValues.isUnreachable(call, boundary)) {
                continue;
            }
            Deque<Access> previous = groups.computeIfAbsent(boundary, ignored -> new ArrayDeque<>());
            boolean presence = !MapIterationReads.read(call);
            boolean reported = false;
            if (!presence) {
                for (Access access : previous) {
                    MethodCallExpr first = access.site();
                    if (!access.presence() && !sameOperation(first, call)) {
                        continue;
                    }
                    MapProbe check = new MapProbe(first);
                    if (!check.sameEntry(call) || check.changedBefore(call)) {
                        continue;
                    }
                    // Пару containsKey + get уже описывает jr:416. Один совет на всю серию повторов.
                    if (!access.presence() && !access.reported()) {
                        result.add(finding(file, first, call));
                    }
                    reported = true;
                    break;
                }
            }
            if (previous.size() >= MAX_RECENT) {
                previous.removeLast();
            }
            previous.addFirst(new Access(call, presence, reported));
        }
    }

    public static boolean sameOperation(MethodCallExpr first, MethodCallExpr second) {
        if (!first.getNameAsString().equals(second.getNameAsString())) {
            return false;
        }
        return first.getArguments().size() == 1 || new MapAccess(first).same(first.getArgument(1), second.getArgument(1));
    }

    public Violation finding(SourceFile file, MethodCallExpr first, MethodCallExpr later) {
        Expression receiver = LocalTypes.aliasReference(later.getScope().orElseThrow());
        int line = first.getBegin().map(position -> position.line).orElse(0);
        String operation = "Map." + later.getNameAsString() + "(...)";
        Violation report = violation(file, later.getName(), operation + " повторно ищет тот же ключ"
                + " (первое чтение в строке " + line + "). Если значение должно оставаться прежним,"
                + " сохраните его в локальную переменную и используйте повторно.");
        if (explainPaths()) {
            report = report.withSteps(List.of(new Violation.Step(file.path(), line, "Первое чтение " + operation, 0),
                    new Violation.Step(file.path(), report.line(), "Повторный поиск ключа", 0)));
        }
        return CollectionKinds.isThreadSafe(receiver) && !SharedState.confined(receiver)
                ? report.withConfidence(Confidence.SUSPICION) : report;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
