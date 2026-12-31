package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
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
import ru.akvine.zond.rules.support.JpqlJoins;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.TestClasses;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Для Page проверяем именно запрос подсчёта и зависимости его фильтра, а не только основную выборку. */
@Component
public class PageCountWithJoinsRule extends AbstractRule implements ProjectRule, ContextRule {
    public record Candidates(Set<String> names, boolean uncertain) {
    }

    @Override
    public String code() {
        return RuleCodes.PAGE_COUNT_WITH_JOINS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет лишние LEFT JOIN в явном или автоматически построенном подсчёте строк для Page";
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
        JpaAssociations associations = new JpaAssociations(ProjectClasses.of(sources));
        PagedQueryUses uses = new PagedQueryUses(sources);
        List<Violation> violations = new ArrayList<>();
        HibernateJoins environment = null;
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (method.getAnnotations().isEmpty() || !PageQuery.returnsPage(method) || TestClasses.isInside(method)) {
                    continue;
                }
                AnnotationExpr query = Queries.find(method).orElse(null);
                if (query == null || Queries.isNative(query)) {
                    continue;
                }
                if (environment == null) {
                    environment = HibernateJoins.of(context);
                }
                Violation finding = inspect(source, method, query, associations, uses, environment, steps);
                if (finding != null) {
                    violations.add(finding);
                }
            }
        }
        return violations;
    }

    public Violation inspect(SourceFile source, MethodDeclaration method, AnnotationExpr query,
                             JpaAssociations associations, PagedQueryUses uses, HibernateJoins environment,
                             DataSteps steps) {
        Optional<String> count = Queries.member(query, "countQuery").flatMap(QueryTexts::constant);
        if (count.isEmpty() && Queries.member(query, "countQuery").isPresent()) {
            return null;
        }
        Optional<String> explicit = count.filter(value -> !value.isBlank());
        if (explicit.isEmpty() && (Queries.member(query, "countName").isPresent()
                || Queries.member(query, "countProjection").isPresent())) {
            return null;
        }
        String text = explicit.or(() -> Queries.text(query)).orElse("");
        if (text.indexOf('#') >= 0) {
            text = associations.names().expandExpressions(text, Optional.of(method));
        }
        JpqlJoins plan = JpqlJoins.parse(text);
        if (plan == null || plan.joins().isEmpty() || plan.grouped()
                || explicit.isPresent() && !plan.sql().is(plan.select() + 1, "count")) {
            return null;
        }
        if (explicit.isEmpty() && plan.joins().stream().anyMatch(JpqlJoins.Join::fetch)
                && environment.retainsFetch(source.path())) {
            return null;
        }
        HibernateJoins.Version version = environment.version(source.path());
        ClassOrInterfaceDeclaration repository = method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                ? owner : null;
        Candidates candidates = unused(plan, explicit.isPresent(), repository, associations, version);
        if (candidates.names().isEmpty()) {
            return null;
        }
        PagedQueryUses.Usage usage = uses.inspect(method);
        if (!usage.paged()) {
            return null;
        }
        String action = explicit.isPresent() ? "Проверьте возможность убрать соединение из countQuery."
                : "Проверьте SQL и при необходимости задайте отдельный countQuery без этого соединения.";
        boolean uncertainProvider = version == HibernateJoins.Version.UNKNOWN && plan.joins().stream()
                .anyMatch(join -> !join.predicate() && candidates.names().contains("'" + join.path() + "'"));
        if (uncertainProvider) {
            action += " Версия ORM не определена. Hibernate 6 может исключить соединение к одной записи сам.";
        }
        Violation finding = violation(source, method, "При подсчёте строк для Page в методе '"
                + method.getNameAsString() + "' может выполняться лишний LEFT JOIN по "
                + String.join(", ", candidates.names()) + ". " + action);
        if (steps != null && usage.call() != null) {
            steps.add(usage.call(), "Запрос страницы с общим количеством строк");
            steps.add(method, "Соединение в подсчёте строк");
            finding = steps.finish(finding);
        }
        return candidates.uncertain() || uncertainProvider && usage.call() != null
                ? finding.withConfidence(Confidence.SUSPICION) : finding;
    }

    public static Candidates unused(JpqlJoins plan, boolean explicit, ClassOrInterfaceDeclaration repository,
                                    JpaAssociations associations, HibernateJoins.Version version) {
        ClassOrInterfaceDeclaration root = associations.entity(plan.entity(), repository);
        Set<String> candidates = new LinkedHashSet<>();
        boolean uncertain = false;
        boolean distinct = plan.distinctRoot(explicit);
        if (!distinct && plan.sql().find(plan.select(), 0, "distinct") >= 0) {
            return new Candidates(Set.of(), false);
        }
        Map<String, ClassOrInterfaceDeclaration> owners = new HashMap<>();
        owners.put(plan.root(), root);
        for (JpqlJoins.Join join : plan.joins()) {
            ClassOrInterfaceDeclaration owner = owners.get(join.owner());
            if (!join.alias().isEmpty()) {
                owners.put(join.alias(), associations.target(owner, join.attribute()));
            }
            if (!join.left() || !owners.containsKey(join.owner()) || join.attribute().contains(".")
                    || plan.needed(join, explicit)) {
                continue;
            }
            JpaAssociations.Kind kind = associations.kind(owner, join.attribute());
            if (kind == JpaAssociations.Kind.OTHER || kind == JpaAssociations.Kind.COLLECTION && !distinct) {
                continue;
            }
            if (version == HibernateJoins.Version.SIX && kind == JpaAssociations.Kind.REFERENCE && !join.predicate()) {
                continue;
            }
            uncertain |= kind == JpaAssociations.Kind.UNKNOWN;
            candidates.add("'" + join.path() + "'");
        }
        return new Candidates(candidates, uncertain);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }
}
