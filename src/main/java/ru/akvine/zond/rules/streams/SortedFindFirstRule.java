package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

@Component
public class SortedFindFirstRule extends AbstractRule {
    private static final String SORTED = "sorted";
    private static final String FIND_FIRST = "findFirst";

    @Override
    public String code() {
        return RuleCodes.SORTED_FIND_FIRST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет sorted().findFirst() вместо min() / max()";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // Именно подряд: sorted().skip(1).findFirst() или sorted().filter(...).findFirst() через min() не выразить
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> FIND_FIRST.equals(call.getNameAsString()) && call.getArguments().isEmpty())
                .filter(call -> call.getScope()
                        .map(Nodes::unwrap)
                        .filter(scope -> scope.isMethodCallExpr()
                                && SORTED.equals(scope.asMethodCallExpr().getNameAsString())
                                && !StreamCardinality.atMostOne(scope))
                        .isPresent())
                .map(call -> violation(sourceFile, call,
                        "sorted(...).findFirst(): ради одного элемента сортируется весь стрим, O(N log N) вместо O(N);"
                                + " используйте min(...) или max(...)"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }
}
