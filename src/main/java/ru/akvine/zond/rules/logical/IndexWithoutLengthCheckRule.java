package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.exceptions.NumericGuardFlow;
import ru.akvine.zond.rules.exceptions.NumericValidationPaths;
import ru.akvine.zond.rules.support.CallerGuards;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Component
public class IndexWithoutLengthCheckRule extends AbstractRule implements ProjectRule {
    // Код вокруг уже ждет, что позиции в строке или части в массиве может не оказаться
    private static final Set<String> ARRAY_FAILURES = Set.of("Exception", "RuntimeException", "Throwable",
            "IndexOutOfBoundsException", "ArrayIndexOutOfBoundsException");
    private static final Set<String> TEXT_FAILURES = Set.of("Exception", "RuntimeException", "Throwable",
            "IndexOutOfBoundsException", "StringIndexOutOfBoundsException");
    private static final Set<String> RANGE_FAILURES = Set.of("Exception", "RuntimeException", "Throwable",
            "IndexOutOfBoundsException");

    @Override
    public String code() {
        return RuleCodes.INDEX_WITHOUT_LENGTH_CHECK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет неверные проверки верхней границы массива и доступ к строкам или частям split без проверки длины";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> files) {
        NumericValidationPaths paths = new NumericValidationPaths(files);
        for (SourceFile source : files) {
            for (ArrayAccessExpr access : source.nodesOf(ArrayAccessExpr.class)) {
                if (access.getParentNode().orElse(null) instanceof MethodCallExpr call
                        && !TestClasses.isInside(call) && call.getNameAsString().startsWith("parse")
                        && call.getArguments().size() == 1 && call.getArgument(0) == access) {
                    CodeContexts.catchingClause(call, Set.of("NumberFormatException")).ifPresent(handler ->
                            paths.remember(call, NumericGuardFlow.rejects(handler)));
                }
            }
        }
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : files) {
            findings.addAll(check(source, paths));
        }
        return findings;
    }

    public List<Violation> check(SourceFile sourceFile, NumericValidationPaths paths) {
        List<Violation> violations = new ArrayList<>();
        checkPositions(sourceFile, violations, paths.guards());
        checkSplitParts(sourceFile, violations, paths);
        for (ArrayAccessExpr access : sourceFile.nodesOf(ArrayAccessExpr.class)) {
            if (InclusiveArrayBound.permitsEnd(access) && !CallerGuards.caught(access, ARRAY_FAILURES)) {
                violations.add(violation(sourceFile, access, "Проверка допускает выход за верхнюю границу массива '"
                        + access.getName() + "'. Значение '" + access.getIndex() + "' должно быть строго меньше длины"));
            }
        }
        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public static Set<String> failures(MethodCallExpr call) {
        return call.getNameAsString().equals("codePointCount") ? RANGE_FAILURES : TEXT_FAILURES;
    }

    public void checkPositions(SourceFile sourceFile, List<Violation> violations, CallerGuards guards) {
        TextPositions positions = new TextPositions();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (call.getScope().isPresent() && TextWindow.POSITIONS.contains(call.getNameAsString())
                    && !CallerGuards.caught(call, failures(call)) && !TestClasses.isInside(call)
                    && !CodeContexts.isDeclaredToFail(call) && !ConstantValues.isUnreachable(call, null)) {
                positions.inspect(call);
            }
        }
        for (TextPositions.Problem problem : positions.problems()) {
            if (guards.proven(problem.call(), problem.receiver(), failures(problem.call()), problem::safeAt)) {
                continue;
            }
            Violation finding = violation(sourceFile, problem.call(), problem.message());
            violations.add(problem.confirmed()
                    ? finding.withLevel(ErrorLevel.MAJOR).confirmedBySyntax(problem.fact()) : finding);
        }
    }

    public void checkSplitParts(SourceFile sourceFile, List<Violation> violations, NumericValidationPaths paths) {
        SplitSources sources = new SplitSources();
        for (ArrayAccessExpr access : sourceFile.nodesOf(ArrayAccessExpr.class)) {
            Expression name = Nodes.unwrap(access.getName());
            if (!name.isNameExpr() && !name.isMethodCallExpr() || TestClasses.isInside(access)) {
                continue;
            }
            Long index = ConstantOperations.number(access.getIndex());
            if (index == null || index < 0 || index > Integer.MAX_VALUE) {
                continue;
            }
            SplitOperation operation = sources.resolve(name);
            if (operation == null || CodeContexts.isDeclaredToFail(access) || CallerGuards.caught(access, ARRAY_FAILURES)
                    || ConstantValues.isUnreachable(access, null)
                    || name instanceof NameExpr ref && new MinimumLength(ref, index + 1, true).proven(access)) {
                continue;
            }
            int size = operation.exactSize();
            if (size >= 0 && index < size) {
                continue;
            }
            String label = name.isNameExpr() ? name.asNameExpr().getNameAsString() + "[" + index + "]"
                    : "элемента с индексом " + index;
            String message = "Для " + label + " нужно не менее " + (index + 1) + " частей после "
                    + operation.call().getNameAsString() + ".";
            if (size >= 0 || operation.exceedsLimit(index)) {
                String fact = size >= 0 ? "Размер полученного массива равен " + size + "."
                        : "Параметр limit ограничивает размер массива. Индекс " + index + " недостижим.";
                violations.add(violation(sourceFile, access, message + " " + fact)
                        .withLevel(ErrorLevel.MAJOR).confirmedBySyntax(fact));
                continue;
            }
            // Для неизвестной строки нулевого элемента нет только в частном случае полного удаления хвоста.
            if (index == 0 || SplitChecks.proven(access, operation, index, sources)) {
                continue;
            }
            if (!operation.compiled() && !operation.includeDelimiters()) {
                String evidence = validation(access, operation.call(), index, paths);
                if (evidence == null) {
                    continue;
                }
                if (!evidence.isEmpty()) {
                    violations.add(violation(sourceFile, access, message + " " + evidence)
                            .withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION));
                    continue;
                }
            }
            String tail = Long.valueOf(0).equals(operation.limit())
                    ? " При нулевом limit пустые части в конце строки отбрасываются." : "";
            violations.add(violation(sourceFile, access, message
                    + " При меньшем числе частей возникает ArrayIndexOutOfBoundsException." + tail));
        }
    }

    public String validation(ArrayAccessExpr access, MethodCallExpr split, long index, NumericValidationPaths paths) {
        if (access.getParentNode().orElse(null) instanceof MethodCallExpr parse
                && parse.getNameAsString().startsWith("parse")) {
            NumericValidationPaths.Validation validation = paths.assess(parse);
            if (validation == NumericValidationPaths.Validation.PROVEN) {
                return null;
            }
            if (validation == NumericValidationPaths.Validation.POSSIBLE) {
                return "В вызывающем коде ранее разбирают ту же часть строки."
                        + " Проверьте остальные пути и неизменность ввода после валидации.";
            }
        }
        if (SplitValidationBranches.validated(split, index)) {
            return "Для выбранного формата в вызывающем коде есть проверка шаблона."
                    + " Проверьте, сохраняется ли формат при повторном чтении и преобразовании поля.";
        }
        return "";
    }
}
