package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JpqlPaths;
import ru.akvine.zond.rules.support.CriteriaPaths;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlSources;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class UnknownFieldInQueryRule extends AbstractRule implements ProjectRule {
    private static final Set<String> FACTORY_METHODS = Set.of("createQuery", "createSelectionQuery", "createMutationQuery");
    private static final Set<String> FACTORIES = Set.of("EntityManager", "Session", "StatelessSession", "SharedSessionContract");
    private static final Set<String> FACTORY_ACCESSORS = Set.of("getEntityManager", "getCurrentSession", "openSession");

    @Override
    public String code() {
        return RuleCodes.UNKNOWN_FIELD_IN_QUERY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет пути к полям сущностей в JPQL и HQL репозиториев, именованных запросов и DAO";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        JpqlPaths paths = new JpqlPaths(classes);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                Queries.find(method).filter(annotation -> !Queries.isNative(annotation)).ifPresent(query -> {
                    String label = "Запрос метода '" + method.getNameAsString() + "'";
                    Queries.text(query).ifPresent(text -> check(paths, source, method, label, text, violations));
                    Queries.countQuery(query).ifPresent(text ->
                            check(paths, source, method, "countQuery метода '" + method.getNameAsString() + "'", text, violations));
                });
            }
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (annotation.getName().getIdentifier().equals("NamedQuery")) {
                    Queries.member(annotation, "query").flatMap(QueryTexts::constant)
                            .ifPresent(text -> check(paths, source, annotation, "@NamedQuery", text, violations));
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                CriteriaPaths.missing(call, classes).ifPresent(name -> violations.add(violation(source, call,
                        "Criteria API обращается к отсутствующему свойству '" + name + "'")));
                if (SqlSources.jmixQuery(call) || FACTORY_METHODS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                        && call.getScope().filter(this::isPersistenceFactory).isPresent()) {
                    QueryVariants.resolve(call.getArgument(0)).forEach(text ->
                            check(paths, source, call, "Запрос в " + call.getNameAsString() + "()", text, violations));
                }
            }
        }
        return violations.stream().distinct().toList();
    }

    public boolean isPersistenceFactory(Expression scope) {
        return LocalTypes.typeOf(scope).map(FACTORIES::contains)
                .orElseGet(() -> scope instanceof MethodCallExpr call && FACTORY_ACCESSORS.contains(call.getNameAsString()));
    }

    public void check(JpqlPaths paths, SourceFile source, Node location, String label, String text, List<Violation> violations) {
        Optional<MethodDeclaration> method = location instanceof MethodDeclaration declaration
                ? Optional.of(declaration) : Optional.empty();
        for (String missing : paths.missing(text, method)) {
            violations.add(violation(source, location, label + " обращается к полю '" + missing
                    + "', которого у сущности нет. Исправьте имя свойства в запросе"));
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
