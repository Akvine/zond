package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class PaginationOverChangingDatasetRule extends EnterpriseRule {
    private static final Pattern COUNTER = Pattern.compile("\\w+");
    private static final Pattern QUERY = Pattern.compile("find(All)?By[A-Z]\\w*");

    public PaginationOverChangingDatasetRule() {
        super(RuleCodes.PAGINATION_OVER_CHANGING_DATASET_RULE_CODE,
                "Растущий OFFSET пропускает строки после изменения условия выборки",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("of")
                .filter(c -> receiver(c).equals("PageRequest") && c.getArguments().size() >= 2)
                .forEach(
                        page ->
                                Nodes.enclosingLoop(page)
                                        .ifPresent(
                                                loop -> {
                                                    String counter =
                                                            ref(page.getArgument(0))
                                                                    .replace("++", "");
                                                    if (!COUNTER.matcher(counter).matches()
                                                            || loop.findFirst(
                                                                            UnaryExpr.class,
                                                                            e ->
                                                                                    e.getOperator()
                                                                                                    .name()
                                                                                                    .endsWith(
                                                                                                            "INCREMENT")
                                                                                            && ref(e
                                                                                                            .getExpression())
                                                                                                    .equals(
                                                                                                            counter))
                                                                    .isEmpty()) {
                                                        return;
                                                    }
                                                    if (!(page.getParentNode().orElse(null)
                                                                    instanceof MethodCallExpr query)
                                                            || !QUERY.matcher(
                                                                            query.getNameAsString())
                                                                    .matches()
                                                            || !Repositories.isRepositoryCall(
                                                                    query)) {
                                                        return;
                                                    }
                                                    assigned(query)
                                                            .ifPresent(
                                                                    rows -> {
                                                                        String name =
                                                                                rows
                                                                                        .getNameAsString();
                                                                        String setter =
                                                                                query.getNameAsString()
                                                                                        .replaceFirst(
                                                                                                "^find(All)?By",
                                                                                                "set");
                                                                        boolean persisted =
                                                                                inside(loop)
                                                                                        .anyMatch(
                                                                                                c ->
                                                                                                        named(
                                                                                                                        c,
                                                                                                                        "saveAll",
                                                                                                                        "deleteAll")
                                                                                                                && receiver(
                                                                                                                                c)
                                                                                                                        .equals(
                                                                                                                                receiver(
                                                                                                                                        query))
                                                                                                                && uses(
                                                                                                                        c,
                                                                                                                        name)
                                                                                                                && before(
                                                                                                                        query,
                                                                                                                        c));
                                                                        if (!persisted
                                                                                && !TransactionScopes
                                                                                        .isInTransaction(
                                                                                                query,
                                                                                                scan
                                                                                                        .graph())) {
                                                                            return;
                                                                        }
                                                                        boolean removed =
                                                                                inside(loop)
                                                                                        .anyMatch(
                                                                                                c ->
                                                                                                        named(
                                                                                                                        c,
                                                                                                                        "deleteAll")
                                                                                                                && uses(
                                                                                                                        c,
                                                                                                                        name)
                                                                                                                && receiver(
                                                                                                                                c)
                                                                                                                        .equals(
                                                                                                                                receiver(
                                                                                                                                        query)));
                                                                        boolean changed =
                                                                                inside(loop)
                                                                                        .filter(
                                                                                                c ->
                                                                                                        named(
                                                                                                                        c,
                                                                                                                        setter)
                                                                                                                && c.getArguments()
                                                                                                                                .size()
                                                                                                                        == 1)
                                                                                        .filter(
                                                                                                c ->
                                                                                                        !ref(c
                                                                                                                        .getArgument(
                                                                                                                                0))
                                                                                                                .equals(
                                                                                                                        ref(
                                                                                                                                query
                                                                                                                                        .getArgument(
                                                                                                                                                0))))
                                                                                        .anyMatch(
                                                                                                c ->
                                                                                                        changesRow(
                                                                                                                c,
                                                                                                                name));
                                                                        if (removed || changed) {
                                                                            scan.report(
                                                                                    page,
                                                                                    "Выборка "
                                                                                            + name
                                                                                            + " уменьшается. Используйте курсор по стабильному ключу");
                                                                        }
                                                                    });
                                                }));
    }

    private boolean changesRow(MethodCallExpr c, String rows) {
        return c.findAncestor(LambdaExpr.class)
                .filter(l -> l.getParameters().size() == 1 && receiver(c).equals(l.getParameter(0).getNameAsString()))
                .filter(l -> l.getParentNode().orElse(null) instanceof MethodCallExpr call
                        && named(call, "forEach") && receiver(call).equals(rows)).isPresent()
                || c.findAncestor(ForEachStmt.class)
                .filter(loop -> ref(loop.getIterable()).equals(rows)
                        && receiver(c).equals(loop.getVariable().getVariable(0).getNameAsString())).isPresent();
    }
}
