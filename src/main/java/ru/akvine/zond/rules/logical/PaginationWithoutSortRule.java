package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.DataSteps;
import ru.akvine.zond.rules.performance.PageOffset;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Component
public class PaginationWithoutSortRule extends AbstractRule implements ProjectRule {
    private static final String CONSEQUENCE = ". Без устойчивого ORDER BY одна запись может попасть на две страницы,"
            + " а другая пропасть из результата. ";

    @Override
    public String code() {
        return RuleCodes.PAGINATION_WITHOUT_SORT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет порядок строк с учётом номера страницы, фактического Sort, настроек контроллера и запроса";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        DataSteps steps = new DataSteps(sources);
        for (PageSorting.Finding finding : new PageSorting(sources).inspect()) {
            violations.add(report(finding, steps));
        }
        for (SourceFile source : sources) {
            for (SqlWindowScan.Finding window : new SqlWindowScan().inspect(source)) {
                String kind = window.jpa() ? "Запрос с setFirstResult без ORDER BY" : "Запрос с OFFSET без ORDER BY";
                violations.add(violation(source, window.origin(), kind + CONSEQUENCE
                        + "Задайте порядок по уникальной колонке или набору колонок во внешнем SELECT.")
                        .withConfidence(window.conditional() ? Confidence.SUSPICION : Confidence.CONFIRMED));
            }
        }
        violations.sort(Comparator.comparing((Violation found) -> found.file().toString()).thenComparingInt(Violation::line));
        return violations;
    }

    public Violation report(PageSorting.Finding finding, DataSteps steps) {
        Violation problem;
        if (finding.origin() instanceof Parameter parameter) {
            problem = violation(finding.source(), parameter, "Параметр '" + parameter.getNameAsString()
                    + "' обработчика запроса без сортировки по умолчанию" + CONSEQUENCE
                    + "Задайте @PageableDefault(sort = \"id\") либо @SortDefault.")
                    .withLevel(ErrorLevel.MINOR).withConfidence(Confidence.SUSPICION);
        } else {
            MethodCallExpr call = (MethodCallExpr) finding.origin();
            PageOffset offset = PageOffset.of(call);
            String factory = offset == null ? call.getNameAsString() + "(...)" : offset.label();
            problem = violation(finding.source(), call.getName(), "'" + factory + "' - страница без сортировки"
                    + CONSEQUENCE + "Задайте порядок с уникальным ключом, например Sort.by(\"id\").")
                    .withConfidence(finding.query() == null ? Confidence.SUSPICION : Confidence.PROBABLE);
        }
        if (!explainPaths() || finding.query() == null) {
            return problem;
        }
        steps.add(finding.origin(), "Параметры страницы");
        steps.calls(finding.route(), "Передача страницы");
        steps.add(finding.query(), "Запрос без явной сортировки");
        return steps.finish(problem);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
