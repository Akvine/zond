package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.RepositoryPagination;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public final class RepositoryPaginationRule extends AbstractRule {
    private static final Pattern QUERY = Pattern.compile("^(find|read|get|query|search|stream|count|exists|delete|remove)([A-Z].*)?$");

    @Override
    public String code() {
        return RuleCodes.REPOSITORY_PAGINATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет совместимость параметров пагинации и типа результата метода Spring Data";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> findings = new ArrayList<>();
        for (ClassOrInterfaceDeclaration repository : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
            if (!repository.isInterface() || !SpringDataTypes.repository(repository)) {
                continue;
            }
            for (MethodDeclaration method : repository.getMethods()) {
                if (method.isStatic() || method.getBody().isPresent() || method.isPrivate()
                        || !QUERY.matcher(method.getNameAsString()).matches() && Queries.find(method).isEmpty()) {
                    continue;
                }
                String problem = RepositoryPagination.problem(method, repository);
                if (!problem.isEmpty()) {
                    findings.add(violation(sourceFile, method, "Spring Data отклонит метод запроса '"
                            + method.getNameAsString() + "' при создании репозитория. " + problem));
                }
            }
        }
        return findings;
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
