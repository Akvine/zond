package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.HibernateJoins;
import ru.akvine.zond.rules.performance.DataSteps;
import ru.akvine.zond.rules.performance.PageQuery;
import ru.akvine.zond.rules.performance.SpecificationFetches;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CriteriaPurpose;
import ru.akvine.zond.rules.support.JpqlJoins;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.TestClasses;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class FetchWithoutOwnerRule extends AbstractRule implements ProjectRule, ContextRule {
    @Override
    public String code() {
        return RuleCodes.FETCH_WITHOUT_OWNER_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет загрузку связи через fetch при отсутствии её владельца в результате запроса";
    }

    @Override
    public List<Violation> check(SourceFile source) {
        return checkProject(List.of(source));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        return checkContext(new ScanContext(Path.of("."), sources, List.of(), List.of()));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<SourceFile> sources = context.sources();
        CallGraph graph = CallGraph.of(sources);
        ActiveInvocations calls = new ActiveInvocations(sources);
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            inspectQueries(source, findings);
            inspectDerivedCount(source, context, findings);
            for (MethodCallExpr site : source.nodesOf(MethodCallExpr.class)) {
                SpecificationFetches.Use use = SpecificationFetches.inspect(site, graph, calls, false);
                if (use == null) {
                    continue;
                }
                SpecificationFetches.Access access = use.accesses().getFirst();
                boolean page = site.getNameAsString().equals("findAll");
                String action = use.purpose() == CriteriaPurpose.EXISTS ? "проверки существования" : "подсчёта строк";
                String message = "В Specification для " + action + " вызывается fetch(), хотя запрос не выбирает "
                        + "сущность-владельца. Hibernate может отклонить запрос"
                        + (page ? " при построении полной страницы" : "") + ". Оставьте загрузку связей только "
                        + "в запросе сущностей. Для фильтрации без загрузки используйте join().";
                Violation finding = violation(source, site.getName(), message);
                if (steps != null) {
                    steps.add(access.site(), "Загрузка связи в Specification");
                    steps.add(site, "Выполнение запроса для " + action);
                    finding = steps.finish(finding);
                }
                findings.add(page || access.conditional() ? finding.withConfidence(Confidence.SUSPICION) : finding);
            }
        }
        return findings;
    }

    public void inspectDerivedCount(SourceFile source, ScanContext context, List<Violation> findings) {
        if (context.textFiles().isEmpty()) {
            return;
        }
        for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
            if (method.getAnnotations().isEmpty() || !PageQuery.returnsPage(method) || TestClasses.isInside(method)
                    || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration repository)
                    || !Queries.isSpringDataRepository(repository)) {
                continue;
            }
            AnnotationExpr query = Queries.find(method).orElse(null);
            if (query == null || Queries.isNative(query) || Queries.member(query, "countName").isPresent()
                    || Queries.member(query, "countQuery").map(value -> QueryTexts.constant(value)
                    .map(text -> !text.isBlank()).orElse(true)).orElse(false)) {
                continue;
            }
            if (!HibernateJoins.of(context).retainsFetch(source.path())) {
                return;
            }
            JpqlJoins plan = Queries.text(query).map(JpqlJoins::parse).orElse(null);
            if (plan != null && !plan.missingOwner() && plan.joins().stream().anyMatch(JpqlJoins.Join::fetch)) {
                findings.add(violation(source, method, "Spring Data JPA 2 может сохранить JOIN FETCH в автоматически "
                        + "построенном COUNT. Hibernate отклоняет его уже при создании репозитория. "
                        + "Задайте отдельный countQuery с теми же условиями без FETCH."));
            }
        }
    }

    public void inspectQueries(SourceFile source, List<Violation> findings) {
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (SqlSources.Query query : SqlSources.javaQueries(source)) {
            Node anchor = query.node().orElse(null);
            if (anchor == null || query.nativeSql() || reported.contains(anchor)
                    || query.text().contains("__zond_fragment__")) {
                continue;
            }
            JpqlJoins plan = JpqlJoins.parse(query.text());
            if (plan == null || !plan.missingOwner()) {
                continue;
            }
            if (anchor.getParentNode().orElse(null) instanceof MethodCallExpr call && !ActiveInvocations.active(call)) {
                continue;
            }
            reported.add(anchor);
            findings.add(violation(source, anchor, "JOIN FETCH требует присутствия сущности-владельца в SELECT. "
                    + "Hibernate может отклонить запрос при создании. Для подсчёта и скалярной проекции "
                    + "оставьте обычный JOIN, если соединение необходимо."));
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }
}
