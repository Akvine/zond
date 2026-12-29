package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CheckThenAdd;

import java.util.ArrayList;
import java.util.List;

@Component
public class ListContainsInLoopRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.LIST_CONTAINS_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный линейный поиск в списках и среди значений Map в циклах и потоках";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        MembershipSources inputs = new MembershipSources(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!search(call.getNameAsString())) {
                    continue;
                }
                MembershipSources.Repeated match = inputs.repeated(call);
                if (match != null && CheckThenAdd.listAddition(call).isEmpty()) {
                    findings.add(finding(source, call.getName(), match));
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                if (!search(reference.getIdentifier())) {
                    continue;
                }
                MembershipSources.Repeated match = inputs.repeated(reference);
                if (match != null) {
                    findings.add(finding(source, reference, match));
                }
            }
        }
        return findings;
    }

    public static boolean search(String method) {
        return method.equals("contains") || method.equals("containsValue");
    }

    public Violation finding(SourceFile source, Node site, MembershipSources.Repeated match) {
        Node origin = match.origin().declaration();
        String name = origin instanceof VariableDeclarator variable ? variable.getNameAsString()
                : ((Parameter) origin).getNameAsString();
        String cost = match.origin().mapValues()
                ? "Поиск по значениям " + name + " может перебирать всю карту для каждого элемента."
                : searchLabel(site, name) + " может перебирать всю коллекцию для каждого элемента.";
        Violation risk = violation(source, site, cost + " В худшем случае это O(N×M). Для стабильных данных"
                + " подготовьте множество перед обходом, если оно сохраняет нужные правила сравнения.");
        if (!explainPaths()) {
            return risk;
        }
        return risk.withSteps(List.of(
                new Violation.Step(source.path(), line(origin), "источник для поиска", 0),
                new Violation.Step(source.path(), line(match.loop()), "повторная обработка элементов", 0),
                new Violation.Step(source.path(), line(site), "линейный поиск", 0)));
    }

    public static String searchLabel(Node site, String name) {
        if (site.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().filter(scope -> scope.isNameExpr()
                && scope.asNameExpr().getNameAsString().equals(name)).isPresent()) {
            return "Поиск " + name + ".contains()";
        }
        return "Проверка contains() по данным из " + name;
    }

    public static int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(1);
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
