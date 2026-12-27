package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.money.DecimalInputs;
import ru.akvine.zond.rules.support.money.DecimalValues;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class BigDecimalMisuseRule extends AbstractRule {
    private static final String BIG_DECIMAL = "BigDecimal";
    private static final String EQUALS = "equals";
    private static final Set<String> FLOATING_TYPES = Set.of("double", "float", "Double", "Float");

    @Override
    public String code() {
        return RuleCodes.BIG_DECIMAL_MISUSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет new BigDecimal(double) и сравнение BigDecimal через equals";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            if (DecimalValues.construction(creation)
                    && (creation.getArguments().size() == 1 || creation.getArguments().size() == 2)
                    && isFloating(creation.getArgument(0)) && !DecimalInputs.nonFinite(creation.getArgument(0))
                    && !DecimalInputs.exactLiteral(creation.getArgument(0))
                    && !isRoundedConversion(creation)) {
                violations.add(violation(sourceFile, creation,
                        "В '" + creation + "' конструктор получает двоичное значение до округления."
                                + " Если нужно сохранить десятичную запись, передайте строку с исходным числом"));
            }
        }

        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            Expression first;
            Expression second;
            if (MethodCalls.isObjectsEquality(call)) {
                first = call.getArgument(0);
                second = call.getArgument(1);
            } else if (EQUALS.equals(call.getNameAsString()) && call.getArguments().size() == 1
                    && call.getScope().isPresent()) {
                first = call.getScope().get();
                second = call.getArgument(0);
            } else {
                continue;
            }

            // Изменение equals(Object) без согласованного изменения hashCode нарушит контракт.
            if (Nodes.unwrap(first).isNullLiteralExpr() || Nodes.unwrap(second).isNullLiteralExpr()
                    || !(isBigDecimal(first) || isBigDecimal(second)) || insideObjectEquality(call)
                    || sameScale(first, second)) {
                continue;
            }
            violations.add(violation(sourceFile, call, "Сравнение BigDecimal через equals в '" + call
                    + "' учитывает масштаб. Значения 2.0 и 2.00 окажутся не равны. Для числового сравнения"
                    + " используйте compareTo(...) == 0 после проверки на null"));
        }
        return violations;
    }

    // Явное округление уже вычисленного значения для вывода. Сам stripTrailingZeros ничего не округляет.
    public boolean isRoundedConversion(ObjectCreationExpr creation) {
        if (creation.getArguments().size() != 2 || ConstantValues.evaluate(creation.getArgument(0)).isPresent()
                || !(creation.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("stripTrailingZeros") || call.getScope().orElse(null) != creation) {
            return false;
        }
        Expression context = Nodes.unwrap(creation.getArgument(1));
        if (!context.isFieldAccessExpr() || !MethodCalls.isType(context.asFieldAccessExpr().getScope(), "MathContext")) {
            return false;
        }
        String precision = context.asFieldAccessExpr().getNameAsString();
        return precision.equals("DECIMAL32") || precision.equals("DECIMAL64")
                && LocalTypes.typeOf(creation.getArgument(0)).filter(type -> type.equals("double")
                        || type.equals("Double")).isPresent();
    }

    public boolean sameScale(Expression first, Expression second) {
        BigDecimal one = DecimalValues.amount(first);
        BigDecimal two = DecimalValues.amount(second);
        if (one != null && two != null) {
            // При различных числах equals и compareTo == 0 дают один и тот же отрицательный ответ.
            return one.scale() == two.scale() || one.compareTo(two) != 0;
        }
        if (isNormalized(first) && isNormalized(second)) {
            return true;
        }
        Optional<Long> scale = explicitScale(first);
        return scale.isPresent() && scale.equals(explicitScale(second));
    }

    public Optional<Long> explicitScale(Expression expression) {
        if (DecimalValues.source(expression) instanceof MethodCallExpr call && call.getNameAsString().equals("setScale")
                && !call.getArguments().isEmpty() && call.getScope().filter(this::isBigDecimal).isPresent()) {
            return ConstantValues.evaluate(call.getArgument(0)).filter(Long.class::isInstance).map(Long.class::cast);
        }
        return Optional.empty();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // 0.1, -0.1, переменная типа double / float
    private boolean isFloating(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof UnaryExpr unary && DecimalInputs.sign(unary)) {
            return isFloating(value.asUnaryExpr().getExpression());
        }
        return value.isDoubleLiteralExpr() || LocalTypes.typeOf(value).filter(FLOATING_TYPES::contains).isPresent();
    }

    // Переменная типа BigDecimal, new BigDecimal(...), BigDecimal.ZERO, BigDecimal.valueOf(...)
    public boolean insideObjectEquality(MethodCallExpr call) {
        return call.findAncestor(MethodDeclaration.class).filter(MethodCalls::overridesObjectEquals).isPresent();
    }

    public boolean isNormalized(Expression expression) {
        Expression value = DecimalValues.source(expression);
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("stripTrailingZeros")
                && call.getArguments().isEmpty() && call.getScope().filter(this::isBigDecimal).isPresent();
    }

    private boolean isBigDecimal(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isThisExpr()) {
            return value.findAncestor(ClassOrInterfaceDeclaration.class)
                    .filter(owner -> owner.getExtendedTypes().stream()
                            .anyMatch(type -> BIG_DECIMAL.equals(type.getNameAsString())))
                    .filter(owner -> owner.getMethodsByName(EQUALS).isEmpty()).isPresent();
        }
        return DecimalValues.decimal(value);
    }
}
