package ru.akvine.zond.rules.exceptions;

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
import ru.akvine.zond.rules.support.PageLimits;

import java.util.ArrayList;
import java.util.List;

@Component
public final class InvalidPageRequestRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.INVALID_PAGE_REQUEST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Обнаруживает отрицательный номер, неположительный размер и переполнение при смене страницы Spring Data";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        PageLimits bounds = new PageLimits(sources);
        DataSteps steps = new DataSteps(sources);
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                PageLimits.Issue issue = bounds.inspect(call);
                if (issue != null) {
                    findings.add(report(source, call, issue, steps));
                }
            }
        }
        return findings;
    }

    public Violation report(SourceFile file, MethodCallExpr call, PageLimits.Issue issue, DataSteps steps) {
        String message = switch (issue.failure()) {
            case NEGATIVE_NUMBER -> "Номер страницы отрицателен. Нумерация в Spring Data начинается с нуля.";
            case NON_POSITIVE_SIZE -> "Размер страницы равен нулю или отрицателен. Передайте положительное число строк.";
            case OVERFLOW -> "Переход с последней представимой страницы переполняет int."
                    + " Ограничьте переход или используйте пагинацию по ключу.";
        };
        Violation finding = violation(file, call.getName(), message + " При таком вызове возникнет IllegalArgumentException.")
                .withConfidence(issue.route().isEmpty() ? Confidence.CONFIRMED : Confidence.PROBABLE);
        if (!explainPaths()) {
            return finding;
        }
        steps.calls(issue.route(), "Передача аргументов страницы");
        steps.add(call, "Проверка границ страницы");
        return steps.finish(finding);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }
}
