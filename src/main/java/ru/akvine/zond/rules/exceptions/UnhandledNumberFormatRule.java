package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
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
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class UnhandledNumberFormatRule extends AbstractRule implements ProjectRule {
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
                if (!NumberParsers.matches(call) || TestClasses.isFixture(file, call)
                        || Nodes.enclosingCallable(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isPresent()) {
                    continue;
                }
                CatchClause handler = CodeContexts.catchingClause(call, HANDLING_EXCEPTIONS)
                        .filter(clause -> !CodeContexts.isDeferred(call, clause.getParentNode().orElse(null))).orElse(null);
                if (handler != null) {
                    paths.remember(call, NumericErrorResults.failure(handler));
                } else {
                    candidates.add(new ParseSite(file, call));
                }
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (ParseSite site : candidates) {
            MethodCallExpr call = site.call();
            if (paths.handledByCallers(call, HANDLING_EXCEPTIONS)) {
                continue;
            }
            NumericText.Result result = NumericText.check(call);
            if (result == NumericText.Result.INVALID) {
                violations.add(violation(site.file(), call, "Константа не соответствует формату или диапазону "
                        + call.getNameAsString() + ". При выполнении возникнет NumberFormatException.")
                        .withConfidence(Confidence.CONFIRMED));
            } else if (result != NumericText.Result.VALID && !CodeContexts.isStartup(call)
                    && !CodeContexts.isDeclaredToFail(call) && !sources.safeOrIntended(call)
                    && !NumericPredicates.validated(call)) {
                NumericValidationPaths.Validation validation = paths.assess(call);
                if (validation == NumericValidationPaths.Validation.PROVEN) {
                    continue;
                }
                if (result == NumericText.Result.MAY_OVERFLOW) {
                    violations.add(violation(site.file(), call,
                            "Формат проверен, но число может превысить диапазон " + call.getNameAsString()
                                    + ". Даже строка из цифр может вызвать NumberFormatException."
                                    + " Проверьте верхнюю границу " + NumberParsers.limit(call) + ".")
                            .withConfidence(Confidence.SUSPICION));
                } else {
                    violations.add(report(site, validation, hints));
                }
            }
        }
        return violations;
    }

    private Violation report(ParseSite site, NumericValidationPaths.Validation validation, NumericConversionHints hints) {
        MethodCallExpr call = site.call();
        if (ExecutionSources.test(site.file())) {
            return violation(site.file(), call, "Вспомогательный код теста разбирает число через "
                    + call.getNameAsString() + ". Проверьте формат фикстуры, если исключение не ожидается.")
                    .withConfidence(Confidence.SUSPICION);
        }
        if (NumericPredicates.broaderFormat(call)) {
            return violation(site.file(), call, "NumberUtils.isCreatable допускает дроби и экспоненциальную запись."
                    + " Целочисленный разбор " + call.getNameAsString() + " отклонит, например, 1.5."
                    + " Используйте тот же парсер при проверке и преобразовании.");
        }
        String hint = validation == NumericValidationPaths.Validation.POSSIBLE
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
