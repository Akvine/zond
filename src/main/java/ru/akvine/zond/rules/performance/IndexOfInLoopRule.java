package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@code list.indexOf(x)} в цикле. Поиск позиции - это перебор списка с начала, и в цикле он повторяется
 * для каждого элемента: O(N×M). Позиции достаточно собрать один раз: проход по списку складывает их
 * в {@code Map<элемент, индекс>}, а в цикле индекс берется из нее за O(1).
 */
@Component
public class IndexOfInLoopRule extends RepeatedSearchRule {
    private static final Set<String> INDEX_SEARCH = Set.of("indexOf", "lastIndexOf");

    @Override
    public String code() {
        return RuleCodes.INDEX_OF_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет List.indexOf() в цикле вместо заранее построенной карты индексов";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        MembershipSources inputs = inputs(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (INDEX_SEARCH.contains(call.getNameAsString()) && !TestClasses.isInside(call)) {
                    add(findings, source, call, inputs, call.getNameAsString());
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                if (INDEX_SEARCH.contains(reference.getIdentifier()) && !TestClasses.isInside(reference)) {
                    add(findings, source, reference, inputs, reference.getIdentifier());
                }
            }
        }
        return findings;
    }

    public void add(List<Violation> findings, SourceFile source, Node site, MembershipSources inputs, String method) {
        MembershipSources.Repeated match = site instanceof MethodCallExpr call
                ? inputs.repeated(call) : inputs.repeated((MethodReferenceExpr) site);
        if (match == null || match.origin().mapValues()) {
            return;
        }
        boolean last = method.equals("lastIndexOf");
        String position = last ? "последнюю позицию" : "первую позицию";
        String message;
        if (isCurrentElement(site, match)) {
            message = method + "() повторно обходит тот же список для каждого элемента. Это O(N²)."
                    + " При повторах возможен неверный индекс, поскольку поиск возвращает " + position
                    + " равного элемента. Если нужна текущая позиция, ведите счетчик при обходе.";
        } else {
            message = method + "() может просматривать весь список для каждого из N запросов, O(N×M)."
                    + " Если список стабилен, подготовьте Map<элемент, индекс> за один проход. Сохраните "
                    + position + " каждого элемента.";
        }
        Node location = site instanceof MethodCallExpr call ? call.getName() : site;
        findings.add(MembershipTrace.explain(violation(source, location, message), inputs, match, explainPaths()));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public static boolean isCurrentElement(Node site, MembershipSources.Repeated match) {
        Node source = match.origin().declaration();
        Node input = site instanceof MethodCallExpr call ? LocalTypes.aliasRoot(call.getArgument(0)).orElse(null) : null;
        Node loop = match.loop();
        if (loop instanceof ForEachStmt each) {
            return LocalTypes.aliasRoot(each.getIterable()).orElse(null) == source && each.getVariable().getVariable(0) == input;
        }
        if (loop instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getParameter(0) == input) {
            loop = lambda.getParentNode().orElse(null);
        }
        if (!(loop instanceof MethodCallExpr operation) || operation.getScope().isEmpty()) {
            return false;
        }
        Expression receiver = Nodes.unwrap(operation.getScope().orElseThrow());
        if (receiver instanceof MethodCallExpr stream && stream.getNameAsString().equals("stream")
                && stream.getScope().isPresent() && stream.getArguments().isEmpty()) {
            receiver = Nodes.unwrap(stream.getScope().orElseThrow());
        }
        return LocalTypes.aliasRoot(receiver).orElse(null) == source;
    }
}
