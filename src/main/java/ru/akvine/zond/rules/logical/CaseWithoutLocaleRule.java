package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.LocaleIndependentText;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class CaseWithoutLocaleRule extends AbstractRule {
    private static final Set<String> CASE_METHODS = Set.of("toLowerCase", "toUpperCase");
    // Между сменой регистра и сравнением строку еще обрезают и чистят
    private static final Set<String> PASSING = Set.of("trim", "strip", "intern", "replace", "substring", "toString");
    // Результат - тот, кого сравнивают: name.toLowerCase().equals(...)
    private static final Set<String> COMPARING = Set.of(
            "equals", "contains", "startsWith", "endsWith", "matches", "indexOf", "compareTo", "hashCode",
            "contentEquals");
    // Результат - то, с чем сравнивают или по чему ищут: ROLES.get(name.toUpperCase()), Kind.valueOf(...)
    private static final Set<String> LOOKING_UP = Set.of(
            "equals", "contains", "startsWith", "endsWith", "indexOf", "compareTo", "contentEquals", "get",
            "getOrDefault", "put", "putIfAbsent", "computeIfAbsent", "containsKey", "remove", "add", "valueOf",
            "of", "forName", "matcher", "isEqualTo");

    // Сравнения, исход которых целиком определяет строка-образец
    private static final Set<String> TEXT_CHECKS = Set.of("equals", "contains", "startsWith", "endsWith", "contentEquals");

    @Override
    public String code() {
        return RuleCodes.CASE_WITHOUT_LOCALE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет toLowerCase() и toUpperCase() без указания локали";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        Map<Statement, Set<String>> reported = new IdentityHashMap<>();
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> CASE_METHODS.contains(call.getNameAsString()))
                .filter(call -> call.getArguments().isEmpty() && call.getScope().isPresent())
                .filter(call -> !TestClasses.isInside(call) && !LocaleIndependentText.source(call.getScope().get()))
                .filter(call -> !isComparedWithNeutralText(call))
                .filter(call -> !repeatsLocalConversion(call, reported))
                .map(call -> report(sourceFile, call))
                .toList();
    }

    private boolean repeatsLocalConversion(MethodCallExpr call, Map<Statement, Set<String>> reported) {
        if (!(call.getScope().orElse(null) instanceof NameExpr name)
                || LocalTypes.findDeclaration(name).flatMap(Nodes::enclosingCallable).isEmpty()) {
            return false;
        }
        Statement statement = call.findAncestor(Statement.class).orElse(null);
        if (statement == null || statement.findFirst(AssignExpr.class).isPresent()) {
            return false;
        }
        String key = call.getBegin().map(position -> position.line).orElse(0)
                + ":" + name.getNameAsString() + ":" + call.getNameAsString();
        return !reported.computeIfAbsent(statement, ignored -> new HashSet<>()).add(key);
    }

    private Violation report(SourceFile sourceFile, MethodCallExpr call) {
        if (call.getParentNode().orElse(null) instanceof MethodCallExpr comparison
                && comparison.getNameAsString().equals("equalsIgnoreCase")) {
            return violation(sourceFile, call, "'" + call + "' перед equalsIgnoreCase меняет регистр дважды."
                    + " Проверьте, достаточно ли сравнения без предварительного преобразования.").withLevel(ErrorLevel.INFO);
        }
        String text = "'" + call + "' зависит от локали по умолчанию.";
        if (isCompared(call) || isComparedLater(call)) {
            return violation(sourceFile, call, text + " Для стабильного сравнения ключей и кодов используйте "
                    + call.getNameAsString() + "(Locale.ROOT).");
        }
        return violation(sourceFile, call, text + " Для технических значений рассмотрите Locale.ROOT,"
                + " для отображения выберите локаль пользователя.").withLevel(ErrorLevel.INFO);
    }

    // name.toLowerCase().trim().equals("admin"), ROLES.get(name.toUpperCase()), switch (type.toLowerCase())
    private boolean isCompared(Expression value) {
        Node current = value;
        Node parent = value.getParentNode().orElse(null);
        // (name.toLowerCase()).trim(): сравнивают то, что получилось после обрезки и замены
        while (parent instanceof EnclosedExpr
                || parent instanceof MethodCallExpr chained && isScope(chained, current)
                && PASSING.contains(chained.getNameAsString())) {
            current = parent;
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof SwitchStmt || parent instanceof SwitchExpr) {
            return true;
        }
        return parent instanceof MethodCallExpr call
                && (isScope(call, current) ? COMPARING : LOOKING_UP).contains(call.getNameAsString());
    }

    /**
     * type.toUpperCase().equals("LONG"), "json".equals(format.toLowerCase()), switch (unit.toLowerCase()) с ветками
     * "day" и "month": от языка системы зависят только буквы i и I, а в строках, с которыми сверяют результат,
     * их нет - исход сравнения в любой локали один и тот же
     */
    private boolean isComparedWithNeutralText(MethodCallExpr value) {
        Node current = value;
        Node parent = value.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr
                || parent instanceof MethodCallExpr chained && isScope(chained, current)
                && PASSING.contains(chained.getNameAsString())) {
            current = parent;
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof MethodCallExpr lookup && !isScope(lookup, current) && current == value
                && (LocaleIndependentText.acceptedNames(lookup) || LocaleIndependentText.hexMatch(lookup))) {
            return true;
        }
        List<Expression> compared;
        if (parent instanceof SwitchStmt switchStmt) {
            compared = switchStmt.getEntries().stream().flatMap(entry -> entry.getLabels().stream()).toList();
        } else if (parent instanceof SwitchExpr switchExpr) {
            compared = switchExpr.getEntries().stream().flatMap(entry -> entry.getLabels().stream()).toList();
        } else if (parent instanceof MethodCallExpr call && isScope(call, current)
                && TEXT_CHECKS.contains(call.getNameAsString())) {
            compared = call.getArguments();
        } else if (parent instanceof MethodCallExpr call && !isScope(call, current) && call.getScope().isPresent()
                && TEXT_CHECKS.contains(call.getNameAsString())) {
            compared = List.of(call.getScope().get());
        } else {
            return false;
        }
        return !compared.isEmpty() && compared.stream()
                .map(Nodes::unwrap)
                .allMatch(text -> text.isStringLiteralExpr()
                        && LocaleIndependentText.neutral(text.asStringLiteralExpr().asString()));
    }

    private boolean isScope(MethodCallExpr call, Node node) {
        return call.getScope().filter(scope -> scope == node).isPresent();
    }

    // String key = name.toLowerCase(); ... roles.containsKey(key)
    private boolean isComparedLater(MethodCallExpr call) {
        if (!(call.getParentNode().orElse(null) instanceof VariableDeclarator variable)) {
            return false;
        }
        return Nodes.enclosingCallable(variable).stream()
                .flatMap(callable -> callable.findAll(NameExpr.class).stream())
                .anyMatch(usage -> usage.getNameAsString().equals(variable.getNameAsString()) && isCompared(usage));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
