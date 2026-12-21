package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.exceptions.NumericValidationPaths;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class IndexWithoutLengthCheckRule extends AbstractRule implements ProjectRule {
    private static final String STRING = "String";
    private static final String SPLIT = "split";
    private static final String FIRST_INDEX = "0";
    private static final String SUBSTRING = "substring";
    private static final Set<String> POSITION_METHODS = Set.of("charAt", SUBSTRING);
    // Код вокруг уже ждет, что позиции в строке или части в массиве может не оказаться
    private static final Set<String> INDEX_FAILURES = Set.of(
            "Exception", "RuntimeException", "Throwable", "IndexOutOfBoundsException",
            "StringIndexOutOfBoundsException", "ArrayIndexOutOfBoundsException");
    // Matcher.start(), Matcher.end(), MatchResult.start(group)
    private static final Set<String> MATCH_POSITIONS = Set.of("start", "end");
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
                        && call.getArguments().size() == 1 && call.getArgument(0) == access
                        && CodeContexts.isCaught(call, Set.of("NumberFormatException"))) {
                    paths.remember(call);
                }
            }
        }
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : files) {
            findings.addAll(check(source, paths));
        }
        return findings;
    }

    private List<Violation> check(SourceFile sourceFile, NumericValidationPaths paths) {
        List<Violation> violations = new ArrayList<>();
        checkPositions(sourceFile, violations);
        checkSplitParts(sourceFile, violations, paths);
        for (ArrayAccessExpr access : sourceFile.nodesOf(ArrayAccessExpr.class)) {
            if (InclusiveArrayBound.permitsEnd(access) && !CodeContexts.isCaught(access, INDEX_FAILURES)) {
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

    // text.charAt(0), text.substring(0, 10)
    private void checkPositions(SourceFile sourceFile, List<Violation> violations) {
        // name.charAt(0) + name.substring(1) - одна и та же непроверенная строка: сообщаем о ней один раз на оператор
        Map<Node, Set<String>> reported = new IdentityHashMap<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (call.getScope().isEmpty() || !isRiskyPosition(call) || isCutByMatch(call)
                    || CodeContexts.isCaught(call, INDEX_FAILURES)) {
                continue;
            }
            Expression scope = Nodes.unwrap(call.getScope().get());
            if (scope instanceof NameExpr name && LocalTypes.typeOf(scope).filter(STRING::equals).isPresent()
                    && !TestClasses.isInside(call) && !CodeContexts.isDeclaredToFail(call)) {
                long required = MinimumLength.required(call);
                if (required == 0 || KnownTextLength.sufficient(name, required)
                        || new MinimumLength(name, required, false).proven(call)
                        || !reported.computeIfAbsent(statementOf(call), key -> new HashSet<>()).add(name.getNameAsString())) {
                    continue;
                }
                violations.add(violation(sourceFile, call,
                        "Для '" + call + "' требуется длина строки не менее " + required
                                + ". При меньшей длине возможно StringIndexOutOfBoundsException."));
            }
        }
    }

    // String[] parts = line.split(","); parts[1]
    private void checkSplitParts(SourceFile sourceFile, List<Violation> violations, NumericValidationPaths paths) {
        for (ArrayAccessExpr access : sourceFile.nodesOf(ArrayAccessExpr.class)) {
            if (!access.getIndex().isIntegerLiteralExpr() || TestClasses.isInside(access)) {
                continue;
            }
            Long index = ConstantOperations.number(access.getIndex());
            Expression name = Nodes.unwrap(access.getName());
            Expression initializer = name.isNameExpr() ? LocalTypes.findInitializer(name).map(Nodes::unwrap).orElse(null) : name;
            if (!(initializer instanceof MethodCallExpr split) || !SPLIT.equals(split.getNameAsString())
                    || index == null || index <= 0 || name.isNameExpr() && isArrayLengthChecked(access)
                    || CodeContexts.isDeclaredToFail(access) || CodeContexts.isCaught(access, INDEX_FAILURES)
                    || SplitChecks.proven(split, index)) {
                continue;
            }
            String evidence = "";
            if (access.getParentNode().orElse(null) instanceof MethodCallExpr parse
                    && parse.getNameAsString().startsWith("parse") && paths.validated(parse)) {
                evidence = "В вызывающем коде ранее разбирают ту же часть строки."
                        + " Проверьте остальные пути и неизменность ввода после валидации.";
            } else if (SplitValidationBranches.validated(split, index)) {
                evidence = "Для выбранного формата в вызывающем коде есть проверка шаблона."
                        + " Проверьте, сохраняется ли формат при повторном чтении и преобразовании поля.";
            }
            if (!evidence.isEmpty()) {
                violations.add(violation(sourceFile, access, "Для '" + access + "' нужно не менее " + (index + 1)
                        + " частей. " + evidence).withLevel(ErrorLevel.INFO).withConfidence(Confidence.SUSPICION));
                continue;
            }
            violations.add(violation(sourceFile, access, "Для '" + access + "' нужно не менее " + (index + 1)
                    + " частей после split. При меньшем числе частей возникает ArrayIndexOutOfBoundsException."
                    + " Учтите, что split без ограничения отбрасывает пустые части в конце строки."));
        }
    }

    // Позиция, которой в короткой строке может не оказаться: charAt(0), substring(3), substring(0, 10),
    // substring(0, text.length() - 1). Нулевое начало у substring есть в любой строке, поэтому
    // substring(0, limit) и substring(0, Math.min(text.length(), 10)) сами по себе о длине ничего не требуют
    private boolean isRiskyPosition(MethodCallExpr call) {
        if (!POSITION_METHODS.contains(call.getNameAsString())) {
            return false;
        }
        boolean substring = SUBSTRING.equals(call.getNameAsString());
        boolean fromStart = substring && call.getArguments().size() == 2
                && isFirstIndex(Nodes.unwrap(call.getArgument(0)));
        return call.getArguments().stream()
                .map(Nodes::unwrap)
                .anyMatch(position -> isLiteralPosition(position, substring))
                || fromStart && isLengthMinusLiteral(Nodes.unwrap(call.getArgument(1)));
    }

    private boolean isFirstIndex(Expression position) {
        return position.isIntegerLiteralExpr() && FIRST_INDEX.equals(position.asIntegerLiteralExpr().getValue());
    }

    private boolean isLiteralPosition(Expression position, boolean substring) {
        return position.isIntegerLiteralExpr() && !(substring && isFirstIndex(position));
    }

    // text.length() - 1: у пустой строки такая граница уходит в минус
    private boolean isLengthMinusLiteral(Expression position) {
        if (!position.isBinaryExpr() || position.asBinaryExpr().getOperator() != BinaryExpr.Operator.MINUS) {
            return false;
        }
        Expression left = Nodes.unwrap(position.asBinaryExpr().getLeft());
        return position.asBinaryExpr().getRight().isIntegerLiteralExpr() && left.isMethodCallExpr()
                && "length".equals(left.asMethodCallExpr().getNameAsString());
    }

    // text.substring(0, matcher.start()): граница - место совпадения в этой же строке, оно всегда внутри нее
    private boolean isCutByMatch(MethodCallExpr call) {
        return call.getArguments().stream()
                .flatMap(argument -> argument.findAll(MethodCallExpr.class).stream())
                .anyMatch(position -> MATCH_POSITIONS.contains(position.getNameAsString())
                        && position.getArguments().size() <= 1 && position.getScope().isPresent());
    }

    private Node statementOf(MethodCallExpr call) {
        return call.findAncestor(Statement.class).map(statement -> (Node) statement).orElse(call);
    }

    private boolean isArrayLengthChecked(ArrayAccessExpr access) {
        Long index = ConstantOperations.number(access.getIndex());
        return index != null && index >= 0
                && new MinimumLength(Nodes.unwrap(access.getName()).asNameExpr(), index + 1, true).proven(access);
    }
}
