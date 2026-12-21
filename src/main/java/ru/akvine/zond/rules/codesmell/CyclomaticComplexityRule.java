package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.WhileStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Component
public class CyclomaticComplexityRule extends SyntaxRule {
    private static final RuleParameter MAX_COMPLEXITY =
            new RuleParameter("max-complexity", 10, "Допустимая цикломатическая сложность метода");
    private static final String METHOD = "метода";
    private static final String CONSTRUCTOR = "конструктора";

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_COMPLEXITY);
    }

    @Override
    public String code() {
        return RuleCodes.CYCLOMATIC_COMPLEXITY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет методы и конструкторы с цикломатической сложностью выше " + value(MAX_COMPLEXITY);
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (method.getBody().isPresent()) {
                report(sourceFile, method, METHOD, method.getNameAsString(), violations);
            }
        }
        // Конструктор ветвится так же, как метод
        for (ConstructorDeclaration constructor : sourceFile.nodesOf(ConstructorDeclaration.class)) {
            report(sourceFile, constructor, CONSTRUCTOR, constructor.getNameAsString(), violations);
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
        return ErrorType.CODE_SMELL;
    }

    private void report(SourceFile sourceFile, Node callable, String kind, String name, List<Violation> violations) {
        if (TestClasses.isInside(callable)) {
            return;
        }
        int complexity = complexity(callable);
        if (complexity > value(MAX_COMPLEXITY)) {
            violations.add(violation(sourceFile, callable,
                    "Цикломатическая сложность " + kind + " '" + name + "' - " + complexity
                            + " при настроенном пороге " + value(MAX_COMPLEXITY)
                            + ". Проверьте покрытие ветвей и возможность разделить независимые части метода."));
        }
    }

    // Считаем за один обход, сохраняя вклад лямбд. Тела локальных и анонимных классов анализируются отдельно.
    private int complexity(Node callable) {
        ArrayDeque<Node> pending = new ArrayDeque<>(callable.getChildNodes());
        int count = 1;
        while (!pending.isEmpty()) {
            Node current = pending.removeLast();
            if (current instanceof BodyDeclaration<?>) {
                continue;
            }
            if (isDecision(current)) {
                count++;
            }
            pending.addAll(current.getChildNodes());
        }
        return count;
    }

    private boolean isDecision(Node node) {
        if (node instanceof BinaryExpr binary) {
            return binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR;
        }
        if (node instanceof SwitchEntry entry) {
            return !entry.getLabels().isEmpty();
        }
        return node instanceof IfStmt || node instanceof ForStmt || node instanceof ForEachStmt
                || node instanceof WhileStmt || node instanceof DoStmt || node instanceof CatchClause
                || node instanceof ConditionalExpr;
    }
}
