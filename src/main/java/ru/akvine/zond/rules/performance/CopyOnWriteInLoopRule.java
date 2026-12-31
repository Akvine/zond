package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.MembershipSources.Access;
import ru.akvine.zond.rules.performance.MembershipSources.Origin;
import ru.akvine.zond.rules.performance.MembershipSources.Repeated;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class CopyOnWriteInLoopRule extends RepeatedSearchRule {
    private static final Set<String> WRITES = Set.of("add", "addIfAbsent", "addAll", "addAllAbsent", "set",
            "addFirst", "addLast", "remove", "removeFirst", "removeLast", "removeAll", "retainAll",
            "replaceAll", "removeIf", "sort");

    @Override
    public String code() {
        return RuleCodes.COPY_ON_WRITE_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное копирование массива при изменении CopyOnWriteArrayList и CopyOnWriteArraySet";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        if (!MembershipSources.present(sources, Access.COPY_ON_WRITE)) {
            return List.of();
        }
        List<Violation> violations = new ArrayList<>();
        Map<Node, Set<Node>> reported = new IdentityHashMap<>();
        MembershipSources inputs = inputs(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!WRITES.contains(call.getNameAsString()) || call.getScope().isEmpty() || TestClasses.isInside(call)) {
                    continue;
                }
                Origin collection = inputs.expression(call.getScope().orElseThrow(), Access.COPY_ON_WRITE, call, 0);
                Repeated match = inputs.repeated(call, collection);
                if (first(reported, match)) {
                    violations.add(report(source, call.getName(), call.getNameAsString(), match, inputs));
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                String operation = reference.getIdentifier();
                if (WRITES.contains(operation) && !TestClasses.isInside(reference)) {
                    Repeated match = inputs.repeated(reference, Access.COPY_ON_WRITE);
                    if (first(reported, match)) {
                        violations.add(report(source, reference, operation, match, inputs));
                    }
                }
            }
        }
        return violations;
    }

    public static boolean first(Map<Node, Set<Node>> reported, Repeated match) {
        return match != null && reported.computeIfAbsent(match.loop(), key ->
                Collections.newSetFromMap(new IdentityHashMap<>())).add(match.origin().declaration());
    }

    public Violation report(SourceFile source, Node site, String method, Repeated match, MembershipSources inputs) {
        String advice = method.startsWith("add")
                ? "Соберите порцию данных и внесите её через addAll или addAllAbsent с учётом порядка и дубликатов."
                : "Если это допустимо, примените изменения за один проход и опубликуйте результат целиком.";
        Violation risk = violation(source, site, "При изменении CopyOnWrite-коллекции через " + method
                + "() может копироваться весь массив. Объём копирования для N изменений растущей коллекции"
                + " может достигать O(N²). " + advice + " Сохраните требуемую видимость изменений для читателей.");
        return MembershipTrace.explain(risk, inputs, match, explainPaths(),
                "коллекция с копированием при записи", "вызов метода изменения", "копирование массива");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
