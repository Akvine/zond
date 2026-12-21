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
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class UnhandledNumberFormatRule extends AbstractRule implements ProjectRule {
    private static final Map<String, String> PARSE_METHODS = Map.of(
            "parseInt", "Integer",
            "parseLong", "Long",
            "parseDouble", "Double",
            "parseFloat", "Float",
            "parseShort", "Short",
            "parseByte", "Byte");

    private static final Set<String> HANDLING_EXCEPTIONS = Set.of(
            "NumberFormatException", "IllegalArgumentException", "RuntimeException", "Exception", "Throwable");

    @Override
    public String code() {
        return RuleCodes.UNHANDLED_NUMBER_FORMAT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет разбор чисел из строк без обработки NumberFormatException";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        NumericValidationPaths paths = new NumericValidationPaths(sourceFiles);
        NumericSources sources = new NumericSources(sourceFiles);
        NumericConversionHints hints = new NumericConversionHints();
        List<ParseSite> candidates = new ArrayList<>();
        for (SourceFile file : sourceFiles) {
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals("addString") && !ExecutionSources.test(file)) {
                    hints.rememberParameter(call);
                }
                String type = PARSE_METHODS.get(call.getNameAsString());
                if (type == null || call.getArguments().isEmpty() || call.getArguments().size() > 2
                        || !MethodCalls.isStaticCallOn(call, "java.lang." + type)) {
                    continue;
                }
                if (handled(call)) {
                    if (!TestClasses.isFixture(file, call)) {
                        paths.remember(call);
                    }
                } else if (!TestClasses.isFixture(file, call)) {
                    candidates.add(new ParseSite(file, call));
                }
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (ParseSite site : candidates) {
            MethodCallExpr call = site.call();
            NumericText.Result result = NumericText.check(call);
            if (result == NumericText.Result.INVALID) {
                violations.add(violation(site.file(), call, "Константа не соответствует формату или диапазону "
                        + call.getNameAsString() + ". При выполнении возникнет NumberFormatException.")
                        .withConfidence(Confidence.CONFIRMED));
            } else if (result != NumericText.Result.VALID && !CodeContexts.isStartup(call)
                    && !CodeContexts.isDeclaredToFail(call) && !sources.safeOrIntended(call)) {
                if (result == NumericText.Result.MAY_OVERFLOW) {
                    violations.add(violation(site.file(), call,
                            "Формат проверен, но число может превысить диапазон " + call.getNameAsString()
                                    + ". Даже строка из цифр может вызвать NumberFormatException."
                                    + " Проверьте верхнюю границу " + NumericText.maximum(call) + ".")
                            .withConfidence(Confidence.SUSPICION));
                } else {
                    violations.add(report(site, paths, hints));
                }
            }
        }
        return violations;
    }

    private boolean handled(MethodCallExpr call) {
        return CodeContexts.catchingClause(call, HANDLING_EXCEPTIONS)
                .filter(clause -> !CodeContexts.isDeferred(call, clause.getParentNode().orElse(null))).isPresent();
    }

    private Violation report(ParseSite site, NumericValidationPaths paths, NumericConversionHints hints) {
        MethodCallExpr call = site.call();
        if (ExecutionSources.test(site.file())) {
            return violation(site.file(), call, "Вспомогательный код теста разбирает число через "
                    + call.getNameAsString() + ". Проверьте формат фикстуры, если исключение не ожидается.")
                    .withConfidence(Confidence.SUSPICION);
        }
        String hint = paths.validated(call)
                ? "В другом методе есть разбор того же значения с обработкой исключения."
                + " Проверьте, что он выполняется до преобразования на всех путях."
                : hints.hint(call);
        if (!hint.isEmpty()) {
            return violation(site.file(), call, call.getNameAsString() + ". " + hint).withConfidence(Confidence.SUSPICION);
        }
        return violation(site.file(), call, "'" + call + "' может выбросить NumberFormatException."
                + " Проверьте формат и диапазон входных данных либо обработайте исключение на границе вызова.");
    }

    public record ParseSite(SourceFile file, MethodCallExpr call) {
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }
}
