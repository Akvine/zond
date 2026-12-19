package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JdbcLikePatterns;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.StringLiterals;
import ru.akvine.zond.rules.support.TestClasses;

@Component
public class LikeWithLeadingWildcardRule extends AbstractRule {
    // like '%abc', like %:name%, like concat('%', :name)
    private static final Pattern LEADING_WILDCARD = Pattern.compile(
            "\\blike\\s+(lower\\s*\\(\\s*)?('%|%\\s*:|%\\s*\\?|concat\\s*\\(\\s*'%')", Pattern.CASE_INSENSITIVE);

    @Override
    public String code() {
        return RuleCodes.LIKE_WITH_LEADING_WILDCARD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет запросы с LIKE, шаблон которого начинается с %";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> issues = new ArrayList<>(StringLiterals.findComplete(sourceFile.unit()).stream()
                .filter(literal -> LEADING_WILDCARD.matcher(literal.text()).find())
                .filter(literal -> !TestClasses.isInside(literal.node()))
                .map(literal -> violation(sourceFile, literal.node(),
                        "Шаблон LIKE начинается с %. На большой таблице проверьте план поиска подстроки."))
                .toList());
        if (sourceFile.nodesOf(MethodCallExpr.class).stream()
                .anyMatch(call -> call.getNameAsString().equals("addValue") || call.getNameAsString().equals("put"))) {
            for (SqlSources.Query query : SqlSources.javaQueries(sourceFile)) {
                JdbcLikePatterns.patterns(query).stream().filter(node -> !TestClasses.isInside(node))
                        .forEach(node -> issues.add(violation(sourceFile, node,
                                "Значение параметра LIKE начинается с %. Если нужен поиск подстроки,"
                                        + " проверьте план запроса и объём данных.").withConfidence(Confidence.SUSPICION)));
            }
        }
        return issues.stream().distinct().toList();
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
