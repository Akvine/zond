package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ActiveInvocations;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class PageWithoutTotalRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.PAGE_WITHOUT_TOTAL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет запросы Spring Data Page, для которых приложение не использует общее число строк и страниц";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        Set<String> names = new HashSet<>();
        names.add("findAll");
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (PageQuery.returnsPage(method)) {
                    names.add(method.getNameAsString());
                }
            }
        }
        List<Violation> findings = new ArrayList<>();
        CallGraph graph = CallGraph.of(sources);
        ActiveInvocations entries = new ActiveInvocations(sources);
        DataSteps steps = new DataSteps(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                if (!names.contains(call.getNameAsString())) {
                    continue;
                }
                PageQuery page = PageQuery.of(call, graph);
                if (page != null) {
                    Violation finding = entries.first(call, route -> inspect(source, page, graph, route, steps));
                    if (finding != null) {
                        findings.add(finding);
                    }
                }
            }
        }
        return findings;
    }

    public Violation inspect(SourceFile source, PageQuery page, CallGraph graph,
                             List<CallGraph.Invocation> route, DataSteps steps) {
        if (!page.paged(route, graph)) {
            return null;
        }
        PageConsumption.Need demand = new PageConsumption(graph).inspect(page.site(), PageConsumption.Caller.of(route));
        if (demand == PageConsumption.Need.TOTAL_OR_ESCAPE) {
            return null;
        }
        String advice = switch (demand) {
            case SLICE -> "Для проверки следующей страницы достаточно отдельного метода с результатом Slice.";
            case UNUSED -> "Результат не читают. Проверьте, нужен ли сам запрос.";
            default -> "Рассмотрите отдельный метод с результатом Slice или List и параметром Pageable.";
        };
        String message = "Для " + page.site().getNameAsString() + "(...) с результатом Page Spring Data может"
                + " выполнить дополнительный COUNT, например при полной странице. Общее число строк и страниц"
                + " здесь не используется. " + advice;
        Violation finding = violation(source, page.site().getName(), message).withConfidence(Confidence.SUSPICION);
        if (!explainPaths()) {
            return finding;
        }
        steps.calls(route.stream().map(CallGraph.Invocation::site).toList(), "Получение страницы");
        steps.add(page.site(), "Запрос Page без использования общего числа записей");
        return steps.finish(finding);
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
