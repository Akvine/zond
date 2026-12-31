package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.RepositoryFetch;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * orders.stream().map(OrderModel::new), а конструктор OrderModel читает order.getClient().getName() у LAZY-связи:
 * список загружен одним запросом, но при сборке DTO за связью каждого элемента уходит еще один - N+1, спрятанный
 * в конвертере.
 */
@Component
public class LazyRelationInMappingRule extends AbstractContextRule {
    private static final String BATCH_FETCH_SIZE = "hibernate.default_batch_fetch_size";
    private final int targetJava;

    public LazyRelationInMappingRule() {
        this(0);
    }

    @Autowired
    public LazyRelationInMappingRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    // Связь сущности, которая загружается при первом обращении
    public record Relation(String entity, String field) {
    }

    public record Project(Map<String, Map<String, String>> lazy, ProjectClasses classes, CallGraph graph) {
    }

    @Override
    public String code() {
        return RuleCodes.LAZY_RELATION_IN_MAPPING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет преобразование списка сущностей в DTO, при котором конвертер читает LAZY-связь"
                + " каждого элемента";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        // hibernate.default_batch_fetch_size: связи догружаются пачками, запроса на каждый элемент нет
        SpringConditions settings = SpringConditions.of(context);
        boolean batchFetching = settings.setting("spring.jpa.properties." + BATCH_FETCH_SIZE)
                .or(() -> settings.setting(BATCH_FETCH_SIZE)).filter(value -> Evidence.positive(value) > 1).isPresent();
        List<SourceFile> sources = context.sources();
        ProjectClasses classes = ProjectClasses.of(sources);
        Map<String, Map<String, String>> lazy = RelationMappings.lazy(classes, batchFetching);
        if (lazy.isEmpty()) {
            return List.of();
        }
        Project project = new Project(lazy, classes, CallGraph.of(sources));
        RelationAnalysis analysis = new RelationAnalysis(context, project, targetJava);
        Set<Relation> fetched = fetchedSomewhere(classes);
        List<Violation> violations = new ArrayList<>();
        DataSteps steps = new DataSteps(sources);
        for (SourceFile source : sources) {
            for (Expression site : source.nodesOf(Expression.class)) {
                List<RelationAnalysis.Access> reads = analysis.reads(site);
                if (!reads.isEmpty()) {
                    violations.add(report(source, site, reads, fetched, steps));
                }
            }
        }
        return violations;
    }

    public Violation report(SourceFile source, Expression site, List<RelationAnalysis.Access> reads,
                            Set<Relation> fetched, DataSteps steps) {
        RelationAnalysis.Access first = reads.getFirst();
        List<String> fields = reads.stream().map(read -> "'" + read.relation().entity()
                + "." + read.relation().field() + "'").distinct().toList();
        String action = fields.size() == 1 ? "читает LAZY-связь " : "читает LAZY-связи ";
        String message = "'" + shorten(site) + "' для каждого элемента " + action + String.join(", ", fields)
                + ". Возможны дополнительные запросы (N+1). Проверьте план загрузки списка, JOIN FETCH,"
                + " @EntityGraph и размер пакета.";
        boolean filtered = reads.stream().allMatch(RelationAnalysis.Access::filtered);
        if (filtered) {
            message += " Запрос ограничивает значение связанного поля. Если оно уникально, все строки могут"
                    + " ссылаться на один объект. Проверьте число разных идентификаторов и границы сессии.";
        }
        if (reads.stream().anyMatch(RelationAnalysis.Access::inverse)) {
            message += " Обратная связь mappedBy замыкает путь в графе. Проверьте по SQL, загрузил ли её Hibernate.";
        }
        if (reads.stream().anyMatch(read -> read.prerequisite() != null)) {
            message += " Обращение условное. Проверьте, как часто к началу итерации уже загружена проверяемая связь.";
        }
        boolean uncertain = reads.stream().allMatch(read -> read.filtered() || read.inverse() || read.prerequisite() != null
                || fetched.contains(read.relation())
                && (read.loading() == null || Evidence.named(read.loading(), "findAll", "findAllById")));
        Violation finding = violation(source, DataSteps.location(site), message)
                .withEvidence(FindingEvidence.at(site, FindingEvidence.Kind.INDIVIDUAL, List.of()))
                .withConfidence(uncertain ? Confidence.SUSPICION : Confidence.PROBABLE);
        if (!explainPaths()) {
            return finding;
        }
        if (first.loading() != null) {
            steps.add(first.loading(), "Загрузка данных для обхода");
        }
        if (site != first.getter()) {
            steps.add(site, "Преобразование элемента");
        }
        for (RelationAnalysis.Access read : reads) {
            steps.add(read.getter(), "Чтение связи " + read.path());
        }
        return steps.finish(finding);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    // Каким запросом загружен список, по месту преобразования видно не всегда
    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    // Сходные планы важны при неизвестной загрузке. Совпадения по имени связи у другой сущности недостаточно.
    public Set<Relation> fetchedSomewhere(ProjectClasses classes) {
        Set<Relation> fetched = new HashSet<>();
        for (ClassOrInterfaceDeclaration repo : classes.all()) {
            if (!repo.isInterface() || repo.getExtendedTypes().isEmpty()) {
                continue;
            }
            String entity = null;
            for (MethodDeclaration method : repo.getMethods()) {
                if (method.getAnnotations().isEmpty()) {
                    continue;
                }
                if (entity == null) {
                    entity = RepositoryEntities.entityOf(repo, classes)
                            .map(ClassOrInterfaceDeclaration::getNameAsString).orElse(null);
                    if (entity == null) {
                        break;
                    }
                }
                for (String path : RepositoryFetch.paths(method, repo, classes).orElse(Set.of())) {
                    fetched.add(new Relation(entity, path));
                }
            }
        }
        return fetched;
    }

    public String shorten(Node site) {
        if (site instanceof MethodCallExpr call) {
            return call.getNameAsString() + "(...)";
        }
        if (site instanceof ObjectCreationExpr creation) {
            return "new " + creation.getType().getNameAsString() + "(...)";
        }
        return site instanceof MethodReferenceExpr reference ? Nodes.referenceLabel(reference) : "преобразование";
    }
}
