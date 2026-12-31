package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * key.toLowerCase().contains(a) || key.toLowerCase().contains(b): одно и то же значение вычисляется в одном
 * выражении дважды. Для строки это лишняя копия, для getCanonicalPath() - обращение к диску, а для запроса
 * к репозиторию - второй запрос к базе.
 */
@Component
public class RepeatedComputationRule extends RepeatedSearchRule {
    // Каждый вызов строит новую строку или массив
    private static final Set<String> TEXT_METHODS = Set.of(
            "toLowerCase", "toUpperCase", "trim", "strip", "split", "replaceAll", "replaceFirst", "replace",
            "toCharArray", "getBytes", "format", "pow");
    // Каждый вызов обращается к файловой системе
    private static final Set<String> FILE_METHODS = Set.of(
            "getCanonicalPath", "getCanonicalFile", "toRealPath");
    private static final Pattern REPOSITORY_READ = Pattern.compile(
            "(find|get|read|query|search|count|exists|load|select|fetch)([A-Z].*)?");
    // it.next().trim(), reader.readLine().trim(): значение от вызова к вызову меняется
    private static final Pattern CHANGING = Pattern.compile(
            "\\b(next\\w*|read\\w*|poll\\w*|pop|take|remove\\w*|random\\w*|incrementAndGet|getAndIncrement)\\(|\\+\\+|--");

    @Override
    public String code() {
        return RuleCodes.REPEATED_COMPUTATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет одно и то же вычисление, повторенное в одном выражении: преобразование строки,"
                + " обращение к диску или запрос к репозиторию";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> result = new ArrayList<>();
        TextTransforms transforms = TextTransforms.of(sources, targetJava());
        for (SourceFile source : sources) {
            result.addAll(check(source, transforms.analysis(source).covered()));
        }
        return result;
    }

    public List<Violation> check(SourceFile sourceFile, Set<Node> invariant) {
        // Типы и аннотации репозитория разрешаем только у совпавших вызовов.
        Map<Node, List<MethodCallExpr>> expressions = new IdentityHashMap<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (call.getScope().isEmpty() || invariant.contains(call)
                    || !TEXT_METHODS.contains(name) && !FILE_METHODS.contains(name)
                    && !REPOSITORY_READ.matcher(name).matches()) {
                continue;
            }
            Node expression = enclosingExpression(call);
            if (expression != null) {
                expressions.computeIfAbsent(expression, ignored -> new ArrayList<>(2)).add(call);
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (List<MethodCallExpr> calls : expressions.values()) {
            if (calls.size() > 1) {
                checkExpression(sourceFile, calls, violations);
            }
        }
        violations.sort((left, right) -> Integer.compare(left.line(), right.line()));
        return violations;
    }

    // Инициализатор, условие и обновление счётчика for выполняются в разное время.
    private Node enclosingExpression(MethodCallExpr call) {
        Node part = call;
        while (part.getParentNode().isPresent()) {
            Node parent = part.getParentNode().get();
            if (parent instanceof LambdaExpr) {
                return parent;
            }
            if (parent instanceof Statement) {
                return parent instanceof ForStmt ? part : parent;
            }
            part = parent;
        }
        return null;
    }

    private void checkExpression(SourceFile source, List<MethodCallExpr> calls, List<Violation> violations) {
        Map<String, List<MethodCallExpr>> candidates = new LinkedHashMap<>();
        for (MethodCallExpr call : calls) {
            candidates.computeIfAbsent(call.getNameAsString(), ignored -> new ArrayList<>(2)).add(call);
        }
        for (List<MethodCallExpr> group : candidates.values()) {
            if (group.size() < 2) {
                continue;
            }
            Map<String, List<MethodCallExpr>> byText = new LinkedHashMap<>();
            for (MethodCallExpr call : group) {
                byText.computeIfAbsent(call.toString(), ignored -> new ArrayList<>(2)).add(call);
            }
            byText.forEach((text, same) -> checkMatchingCalls(source, text, same, violations));
        }
    }

    private void checkMatchingCalls(SourceFile source, String text, List<MethodCallExpr> same,
                                    List<Violation> violations) {
        if (same.size() < 2 || TestClasses.isInside(same.getFirst())) {
            return;
        }
        MethodCallExpr repeated = same.get(1);
        if (changesBetweenCalls(repeated, text) || isEitherOr(same.getFirst(), repeated)) {
            return;
        }
        ErrorLevel severity = level(repeated);
        if (severity != null) {
            violations.add(violation(source, repeated,
                    "'" + Nodes.text(repeated) + "' вычисляется в одном выражении " + same.size() + " раза."
                            + " Вычислите значение один раз и сохраните в переменную").withLevel(severity));
        }
    }

    private boolean changesBetweenCalls(MethodCallExpr call, String text) {
        if (!CHANGING.matcher(text).find()) {
            return false;
        }
        // readById на репозитории читает запись. readLine и read на потоке меняют его позицию.
        if (!call.getNameAsString().startsWith("readBy")) {
            return true;
        }
        return call.getScope().filter(scope -> CHANGING.matcher(scope.toString()).find()).isPresent()
                || call.getArguments().stream().anyMatch(arg -> CHANGING.matcher(arg.toString()).find());
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    // null - вызов дешевый, повторять его не жалко
    private ErrorLevel level(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        if (FILE_METHODS.contains(call.getNameAsString()) || REPOSITORY_READ.matcher(call.getNameAsString()).matches()
                && (Repositories.isRepositoryCall(call) || Repositories.isRepositoryByType(call))) {
            return ErrorLevel.MINOR;
        }
        return TEXT_METHODS.contains(call.getNameAsString()) ? ErrorLevel.INFO : null;
    }

    // flag ? name.trim() : name.trim().toLowerCase(): выполняется только одна из веток
    private boolean isEitherOr(MethodCallExpr first, MethodCallExpr second) {
        Node current = first.getParentNode().orElse(null);
        while (current != null && !(current instanceof Statement)) {
            if (current instanceof ConditionalExpr choice
                    && inside(choice.getThenExpr(), first) != inside(choice.getThenExpr(), second)
                    && inside(choice.getElseExpr(), first) != inside(choice.getElseExpr(), second)) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean inside(Node branch, Node node) {
        return branch == node || Nodes.isInside(node, branch);
    }
}
