package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.CompilationUnit;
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
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.PageRequestCall;
import ru.akvine.zond.rules.support.PageSources;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class UnboundedPageSizeRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.UNBOUNDED_PAGE_SIZE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет размер страницы, который приходит из запроса и ничем не ограничен";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        PageSources sources = null;
        Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
        sourceFiles.forEach(sourceFile -> files.put(sourceFile.unit(), sourceFile));
        DataSteps steps = new DataSteps(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                PageRequestCall request = PageRequestCall.of(call);
                if (request == null || request.size().isLiteralExpr() || ConstantValues.isUnreachable(call, null)
                        || LazyPipeline.insideDormantCallback(call)) {
                    continue;
                }
                if (sources == null) {
                    sources = new PageSources(sourceFiles);
                }
                Set<MethodCallExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
                for (PageSources.Input input : sources.inputs(request.size())) {
                    MethodCallExpr use = input.route().isEmpty() ? call : input.route().getFirst();
                    SourceFile file = use.findCompilationUnit().map(files::get).orElse(source);
                    if (reported.add(use)) {
                        violations.add(report(file, use, request, input, steps));
                    }
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    public Violation report(SourceFile file, MethodCallExpr use, PageRequestCall request, PageSources.Input input,
                            DataSteps steps) {
        String message = "Размер страницы '" + input.label() + "' приходит из запроса без верхнего ограничения."
                + " При большом значении приложение может загрузить в память слишком много записей.";
        if (input.inactive()) {
            message += " На поле есть ограничение, но не видна каскадная проверка. Проверьте @Valid на пути к полю.";
        } else {
            message += " Ограничьте размер через @Max с включённой валидацией или Math.min(size, предел).";
        }
        Violation finding = violation(file, use, message);
        if (input.inactive()) {
            finding = finding.withConfidence(Confidence.SUSPICION);
        }
        if (!explainPaths()) {
            return finding;
        }
        steps.add(input.parameter(), "Размер из HTTP-запроса");
        steps.calls(input.route(), "Передача размера");
        steps.add(request.site(), "Создание страницы");
        return steps.finish(finding);
    }
}
