package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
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
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.RepositoryFetch;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class FetchJoinWithPaginationRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.FETCH_JOIN_WITH_PAGINATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет загрузку коллекции вместе с постраничной выборкой через JOIN FETCH, EntityGraph или Criteria";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        ProjectClasses classes = ProjectClasses.of(sources);
        JpaAssociations associations = new JpaAssociations(classes);
        JpaFetchWindows windows = new JpaFetchWindows(classes, associations);
        PagedQueryUses uses = new PagedQueryUses(sources);
        CallGraph graph = CallGraph.of(sources);
        ActiveInvocations calls = new ActiveInvocations(sources);
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (method.getAnnotations().isEmpty() || method.getBody().isPresent()
                        || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
                    continue;
                }
                JpaAssociations.Fetch fetch = collection(method, owner, classes, associations);
                if (fetch == null || TestClasses.isInside(method)) {
                    continue;
                }
                PagedQueryUses.Usage usage = uses.inspect(method);
                if (!usage.paged()) {
                    continue;
                }
                Violation finding = violation(source, method, message(fetch, method.getNameAsString()));
                if (steps != null) {
                    if (usage.call() != null) {
                        steps.add(usage.call(), "Запрос страницы");
                    }
                    steps.add(method, "Загрузка связи вместе с корневой сущностью");
                    finding = steps.finish(finding);
                }
                violations.add(fetch.certain() ? finding : finding.withConfidence(Confidence.SUSPICION));
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                SpecificationFetches.Use use = SpecificationFetches.inspect(call, graph, calls, true);
                if (use == null) {
                    continue;
                }
                for (SpecificationFetches.Access access : use.accesses()) {
                    JpaAssociations.Fetch fetch = associations.collection(use.entity(), Set.of(access.path()));
                    if (fetch != null) {
                        Violation finding = violation(source, call.getName(), message(fetch, call.getNameAsString()));
                        if (steps != null) {
                            steps.add(access.site(), "Загрузка коллекции в Specification");
                            steps.add(call, "Чтение страницы");
                            finding = steps.finish(finding);
                        }
                        violations.add(fetch.certain() && !access.conditional() ? finding
                                : finding.withConfidence(Confidence.SUSPICION));
                        break;
                    }
                }
            }
            for (JpaFetchWindows.Finding risk : windows.inspect(source)) {
                Violation finding = violation(source, risk.execution().getName(), message(risk.fetch(),
                        risk.execution().getNameAsString()));
                if (steps != null) {
                    steps.add(risk.factory(), "Создание запроса с загрузкой связи");
                    steps.add(risk.limit(), "Ограничение страницы через " + risk.limit().getNameAsString() + "(...)");
                    steps.add(risk.execution(), "Чтение результатов");
                    finding = steps.finish(finding);
                }
                violations.add(risk.fetch().certain() && !risk.conditional() ? finding
                        : finding.withConfidence(Confidence.SUSPICION));
            }
        }
        return violations;
    }

    public static JpaAssociations.Fetch collection(MethodDeclaration method, ClassOrInterfaceDeclaration owner,
                                                    ProjectClasses classes, JpaAssociations associations) {
        AnnotationExpr query = Queries.find(method).orElse(null);
        boolean graph = Annotations.findEffective(method, Set.of("EntityGraph")).isPresent();
        if (query == null && !graph || query != null && Queries.isNative(query)) {
            return null;
        }
        Set<String> loaded = new HashSet<>();
        if (graph) {
            RepositoryFetch.paths(method, owner, classes).ifPresent(loaded::addAll);
        }
        String name = "";
        if (query != null) {
            String text = Queries.text(query).orElse("");
            if (text.indexOf('#') >= 0) {
                text = associations.names().expandExpressions(text, Optional.of(method));
            }
            RepositoryFetch.Plan plan = RepositoryFetch.plan(text).orElse(null);
            if (plan != null) {
                name = plan.entity();
                loaded.addAll(plan.loaded());
            }
        }
        return loaded.isEmpty() ? null : associations.collection(associations.entity(name, owner), loaded);
    }

    public static String message(JpaAssociations.Fetch fetch, String method) {
        String relation = fetch.certain() ? "коллекции" : "возможной коллекции";
        return "Загрузка " + relation + " '" + fetch.path() + "' вместе со страницей в " + method
                + "() может заставить Hibernate прочитать все подходящие строки и выделить страницу в памяти. "
                + "Сначала выберите страницу идентификаторов с устойчивой сортировкой, "
                + "затем загрузите связи для этих идентификаторов и восстановите порядок.";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
