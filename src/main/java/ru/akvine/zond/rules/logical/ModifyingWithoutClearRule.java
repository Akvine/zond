package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SqlTokens;

/** Массовое изменение строк может оставить ранее загруженные сущности со старыми значениями. */
@Component
public class ModifyingWithoutClearRule extends AbstractRule implements ProjectRule {
    private static final Set<String> CHANGES_EXISTING = Set.of("update", "delete", "merge", "replace");

    @Override
    public String code() {
        return RuleCodes.MODIFYING_WITHOUT_CLEAR_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет @Modifying-запросы, после которых в контексте JPA могут остаться устаревшие сущности";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (!needsCheck(method)) {
                    continue;
                }
                BulkQueryContext context =
                        new BulkQueryContext(method, CallGraph.of(sourceFiles), ProjectClasses.of(sourceFiles));
                BulkQueryContext.Evidence evidence = context.inspect();
                if (evidence == BulkQueryContext.Evidence.CLEAN) {
                    continue;
                }
                String text = "@Modifying на методе '" + method.getNameAsString() + "' без clearAutomatically = true."
                        + " Запрос меняет строки в обход контекста JPA.";
                if (evidence == BulkQueryContext.Evidence.LOADED) {
                    violations.add(violation(sourceFile, method, text + " До вызова могли загрузить затронутые сущности."
                            + " Перед повторным использованием обновите их или очистите контекст,"
                            + " предварительно сохранив отложенные изменения."));
                } else {
                    violations.add(violation(sourceFile, method, text + " Путь вызова или границы транзакции неизвестны."
                                    + " Проверьте, используются ли после запроса ранее загруженные сущности.")
                            .withConfidence(Confidence.SUSPICION));
                }
            }
        }
        return violations;
    }

    public boolean needsCheck(MethodDeclaration method) {
        Optional<AnnotationExpr> modifying = Annotations.find(method, "Modifying");
        if (modifying.isEmpty() || Queries.member(modifying.get(), "clearAutomatically")
                .flatMap(ConstantValues::condition)
                .orElse(false)) {
            return false;
        }
        String annotation = modifying.get().getNameAsString();
        if (otherStore(annotation) || method.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream())
                .anyMatch(entry -> !annotation.contains(".") && entry.getNameAsString().endsWith(".Modifying")
                        && otherStore(entry.getNameAsString()))) {
            return false;
        }
        return !Queries.find(method).flatMap(Queries::text).map(this::insertOnly).orElse(false);
    }

    public boolean otherStore(String name) {
        return name.startsWith("org.springframework.data.") && !name.startsWith("org.springframework.data.jpa.");
    }

    // ON CONFLICT DO NOTHING оставляет существующие строки без изменений.
    // Проверяем все уровни запроса, так как изменяющая операция может быть внутри CTE.
    public boolean insertOnly(String query) {
        SqlTokens tokens = SqlTokens.parse(query);
        if (!tokens.singleStatement() || !tokens.is(tokens.command(), "insert")) {
            return false;
        }
        for (int i = 0; i < tokens.size(); i++) {
            if (CHANGES_EXISTING.contains(tokens.symbol(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
