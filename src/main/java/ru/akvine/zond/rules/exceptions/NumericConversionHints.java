package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Признаки частичной защиты. Наличие проверки или поставщика само по себе не доказывает корректность ввода. */
public final class NumericConversionHints {
    private static final Set<String> INTEGERS = Set.of("Integer", "Short", "Byte");
    private final Map<String, Boolean> jobParameters = new HashMap<>();

    public void rememberParameter(MethodCallExpr write) {
        if (write.getArguments().size() < 2 || write.getScope().flatMap(LocalTypes::typeOf)
                .filter("JobParametersBuilder"::equals).isEmpty()) {
            return;
        }
        Expression value = write.getArgument(1);
        boolean numeric = value instanceof MethodCallExpr call && call.getNameAsString().equals("toString")
                && call.getArguments().isEmpty() && call.getScope().flatMap(LocalTypes::typeOf).filter(INTEGERS::contains).isPresent();
        jobParameters.merge(Nodes.text(write.getArgument(0)), numeric, (left, right) -> left && right);
    }

    public String hint(MethodCallExpr parse) {
        Expression argument = NumericText.initial(parse.getArgument(0));
        if (argument instanceof MethodCallExpr call && jobParameter(call) && NumericText.safeDigits(parse) >= 9) {
            return "В проекте параметр задания записывается как текст целого числа."
                    + " Проверьте формат при внешнем запуске или перезапуске задания.";
        }
        if (argument instanceof BinaryExpr join && join.getOperator() == BinaryExpr.Operator.PLUS
                && join.findAll(Expression.class).stream().map(NumericText::initial)
                .anyMatch(value -> value instanceof MethodCallExpr part && part.getNameAsString().equals("getYear")
                        && part.getScope().flatMap(LocalTypes::typeOf).filter("LocalDate"::equals).isPresent())) {
            return "Значение собирается из полей даты. Проверьте диапазон года и итогового числа.";
        }
        if (argument.findAll(ArrayAccessExpr.class).stream().anyMatch(access -> checkedBeforeSplit(access, parse))) {
            return "Перед разбиением строки проверяется её формат. Убедитесь, что допустимые части"
                    + " укладываются в диапазон числа и соответствуют системе счисления.";
        }
        return "";
    }

    private boolean jobParameter(MethodCallExpr expression) {
        Expression read = expression;
        if (expression.getNameAsString().equals("requireNonNull") && !expression.getArguments().isEmpty()
                && MethodCalls.isStaticCallOn(expression, "java.util.Objects")) {
            read = expression.getArgument(0);
        }
        return read instanceof MethodCallExpr get && get.getNameAsString().equals("getString")
                && get.getArguments().size() == 1 && get.getScope().filter(Expression::isMethodCallExpr)
                .map(Expression::asMethodCallExpr).filter(call -> call.getNameAsString().equals("getJobParameters")).isPresent()
                && jobParameters.getOrDefault(Nodes.text(get.getArgument(0)), false);
    }

    private boolean checkedBeforeSplit(ArrayAccessExpr access, MethodCallExpr parse) {
        if (!(NumericText.initial(access.getName()) instanceof MethodCallExpr split)
                || !split.getNameAsString().equals("split") || split.getScope().isEmpty()) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(split.getScope().get()).orElse(null);
        return declared != null && !ConstantValues.isReassigned(declared)
                && Guards.isProven(parse, (check, truth) -> truth && check instanceof MethodCallExpr call
                && validator(call, declared), assertion -> false);
    }

    private boolean validator(MethodCallExpr check, Node declared) {
        if (check.getNameAsString().equals("matches")
                && check.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == declared) {
            return true;
        }
        if (check.getArguments().size() != 1 || LocalTypes.findDeclaration(check.getArgument(0)).orElse(null) != declared) {
            return false;
        }
        return check.findAncestor(ClassOrInterfaceDeclaration.class)
                .flatMap(owner -> MethodCalls.findCallee(check, owner))
                .filter(method -> method.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("matches")).isPresent())
                .isPresent();
    }
}
