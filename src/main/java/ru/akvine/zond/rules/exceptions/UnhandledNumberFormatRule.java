package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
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
import ru.akvine.zond.rules.support.CallerGuards;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;

import static ru.akvine.zond.rules.exceptions.NumberParsers.HANDLING_EXCEPTIONS;
import static ru.akvine.zond.rules.exceptions.NumberParsers.NULL_EXCEPTIONS;

@Component
public class UnhandledNumberFormatRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.UNHANDLED_NUMBER_FORMAT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет разбор чисел без проверки формата, диапазона или явно возможного null";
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
                }
                if (handler == null || NumberParsers.nullThrowsNpe(call) && !CallerGuards.caught(call, NULL_EXCEPTIONS)) {
                    candidates.add(new ParseSite(file, call, handler != null));
                }
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (ParseSite site : candidates) {
            MethodCallExpr call = site.call();
            NumericText.Result encoded = EncodedDigits.assess(call);
            if (encoded == NumericText.Result.VALID) {
                continue;
            }
            NumericAlternatives inputs = NumericCallerInputs.analyze(call, paths.guards());
            if (!inputs.unknown() && inputs.absent() == null && inputs.invalid() == null) {
                continue;
            }
            boolean formatHandled = site.formatCaught() || paths.handledByCallers(call, HANDLING_EXCEPTIONS);
            if (inputs.absent() != null) {
                boolean npe = NumberParsers.nullThrowsNpe(call);
                boolean handled = npe ? CallerGuards.caught(call, NULL_EXCEPTIONS)
                        || paths.handledByCallers(call, NULL_EXCEPTIONS) : formatHandled;
                if (!handled) {
                    violations.add(nullProblem(site, inputs, paths.guards(), npe));
                    continue;
                }
            }
            if (formatHandled) {
                continue;
            }
            if (inputs.invalid() != null) {
                violations.add(invalidText(site, inputs, paths.guards()));
                continue;
            }
            if (!inputs.unknown()) {
                continue;
            }
            NumericText.Result result = encoded == NumericText.Result.UNKNOWN ? NumericText.check(call) : encoded;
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

    public Violation nullProblem(ParseSite site, NumericAlternatives inputs, CallerGuards guards, boolean npe) {
        String exception = npe ? "NullPointerException" : "NumberFormatException";
        String prefix = inputs.alwaysNull() ? "Аргумент равен null." : "По одному из путей аргумент равен null.";
        Violation issue = violation(site.file(), site.call(), prefix + " Вызов " + site.call().getNameAsString()
                + " с таким аргументом вызывает " + exception + ". Проверьте результат до преобразования.")
                .withConfidence(inputs.alwaysNull() ? Confidence.CONFIRMED : Confidence.PROBABLE);
        return explain(issue, inputs.absent(), guards, "Источник null", exception);
    }

    public Violation invalidText(ParseSite site, NumericAlternatives inputs, CallerGuards guards) {
        String prefix = inputs.alwaysInvalidText() ? "Строка не соответствует" : "Один из вариантов строки не соответствует";
        Violation issue = violation(site.file(), site.call(), prefix + " формату или диапазону "
                + site.call().getNameAsString() + ". Этот вариант вызовет NumberFormatException.")
                .withConfidence(inputs.alwaysInvalidText() ? Confidence.CONFIRMED : Confidence.PROBABLE);
        return explain(issue, inputs.invalid(), guards, "Строка за пределами формата или диапазона", "NumberFormatException");
    }

    public Violation explain(Violation issue, Node origin, CallerGuards guards, String action, String exception) {
        if (!explainPaths()) {
            return issue;
        }
        SourceFile source = guards.sourceOf(origin).orElse(null);
        int line = origin.getBegin().map(position -> position.line).orElse(0);
        if (source == null || line <= 0 || source.path().equals(issue.file()) && line == issue.line()) {
            return issue;
        }
        return issue.withSteps(List.of(new Violation.Step(source.path(), line, action, 0),
                new Violation.Step(issue.file(), issue.line(), "Разбор числа может вызвать " + exception, 0)));
    }

    public Violation report(ParseSite site, NumericValidationPaths.Validation validation, NumericConversionHints hints) {
        MethodCallExpr call = site.call();
        if (ExecutionSources.test(site.file())) {
            return violation(site.file(), call, "Вспомогательный код теста разбирает число через "
                    + call.getNameAsString() + ". Проверьте формат фикстуры, если NumberFormatException не ожидается.")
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
            return violation(site.file(), call, "Вызов " + call.getNameAsString() + " может вызвать NumberFormatException. "
                    + hint).withConfidence(Confidence.SUSPICION);
        }
        return violation(site.file(), call, "Вызов " + call.getNameAsString() + " может выбросить NumberFormatException."
                + " Проверьте формат и диапазон входных данных либо обработайте исключение на границе вызова.");
    }

    public record ParseSite(SourceFile file, MethodCallExpr call, boolean formatCaught) {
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
