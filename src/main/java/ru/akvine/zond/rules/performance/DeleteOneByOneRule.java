package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.TestClasses;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Component
public class DeleteOneByOneRule extends AbstractRule implements ProjectRule, ContextRule {
    private static final String CASCADES = " Проверьте каскады, orphanRemoval, @PreRemove, версионирование,"
            + " мягкое удаление и синхронизацию контекста. Массовый запрос может изменить это поведение.";

    @Override
    public String code() {
        return RuleCodes.DELETE_ONE_BY_ONE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет поштучное удаление множества сущностей через методы Spring Data JPA";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkProject(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        return checkContext(new ScanContext(Path.of("."), sourceFiles, List.of(), List.of()));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<SourceFile> sources = context.sources();
        ProjectClasses classes = ProjectClasses.of(sources);
        DeleteArguments arguments = new DeleteArguments(sources);
        DeleteKeys keys = new DeleteKeys(context, classes, arguments);
        DeleteOperations operations = new DeleteOperations(classes, arguments);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sources) {
            for (ClassOrInterfaceDeclaration type : source.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!type.isInterface() || type.getMethods().stream().noneMatch(DeleteOperations::derived)
                        || TestClasses.isInside(type)) {
                    continue;
                }
                ClassOrInterfaceDeclaration entity = RepositoryEntities.entityOf(type, classes).orElse(null);
                if (!DeleteOperations.managed(type, entity)) {
                    continue;
                }
                for (MethodDeclaration method : type.getMethods()) {
                    if (DeleteOperations.derived(method) && !keys.limited(method, entity)) {
                        violations.add(violation(source, method.getName(), "Метод '" + method.getNameAsString()
                                + "' без @Query загружает подходящие сущности в память и удаляет их по одной."
                                + " Для больших выборок рассмотрите @Modifying с @Query(\"delete from ... where ...\")."
                                + CASCADES));
                    }
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                DeleteOperations.Removal removal = operations.call(call);
                if (removal != null) {
                    violations.add(report(source, removal));
                }
            }
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                DeleteOperations.Removal removal = operations.reference(reference);
                if (removal != null) {
                    violations.add(report(source, removal));
                }
            }
        }
        return violations;
    }

    public Violation report(SourceFile file, DeleteOperations.Removal removal) {
        String description;
        if (removal.entireTable()) {
            description = "читает всю таблицу в память и удаляет записи по одной."
                    + " Для больших таблиц рассмотрите deleteAllInBatch().";
        } else if (removal.ids()) {
            description = "перебирает ключи, может читать каждую сущность и удаляет записи по одной."
                    + " Для крупных наборов рассмотрите deleteAllByIdInBatch(ids) порциями с учётом лимита параметров.";
        } else {
            description = "удаляет сущности по одной."
                    + " Для крупных наборов рассмотрите deleteAllInBatch(entities) или deleteAllByIdInBatch(ids) порциями.";
        }
        return violation(file, removal.site(), "'" + removal.label() + "' в типовой реализации Spring Data JPA "
                + description + CASCADES);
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
