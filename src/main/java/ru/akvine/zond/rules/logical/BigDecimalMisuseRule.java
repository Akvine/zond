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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class BigDecimalMisuseRule extends AbstractRule {
    // 0.5d, 12.0F
    private static final Pattern TYPE_SUFFIX = Pattern.compile("[dDfF]$");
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
            if (BIG_DECIMAL.equals(creation.getType().getNameAsString())
                    && (creation.getArguments().size() == 1 || creation.getArguments().size() == 2)
                    && isFloating(creation.getArgument(0)) && !isExactLiteral(creation.getArgument(0))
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
        if (isNormalized(first) && isNormalized(second)) {
            return true;
        }
        Optional<Long> scale = explicitScale(first);
        return scale.isPresent() && scale.equals(explicitScale(second));
    }

    public Optional<Long> explicitScale(Expression expression) {
        if (Nodes.unwrap(expression) instanceof MethodCallExpr call && call.getNameAsString().equals("setScale")
                && !call.getArguments().isEmpty() && call.getScope().filter(this::isBigDecimal).isPresent()) {
            return ConstantValues.evaluate(call.getArgument(0)).filter(Long.class::isInstance).map(Long.class::cast);
        }
        return Optional.empty();
    }

    // new BigDecimal(0.00), new BigDecimal(1299.0), new BigDecimal(0.5): такое число двоичная дробь хранит точно,
    // и погрешности в нем нет
    private boolean isExactLiteral(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (!value.isDoubleLiteralExpr()) {
            return false;
        }
        String raw = value.asDoubleLiteralExpr().getValue().replace("_", "");
        String text = TYPE_SUFFIX.matcher(raw).replaceAll("");
        try {
            // Конструктор от double здесь нужен намеренно: он дает точное двоичное значение, с которым и
            // сравнивается десятичная запись
            double binary = raw.endsWith("f") || raw.endsWith("F") ? Float.parseFloat(text) : Double.parseDouble(text);
            // zond:ignore jr:26
            return new BigDecimal(binary).compareTo(new BigDecimal(text)) == 0;
        } catch (NumberFormatException exception) {
            // Шестнадцатеричная запись дробного числа: проверять нечем, оставляем находку
            return false;
        }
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
        if (value.isUnaryExpr() && value.asUnaryExpr().getOperator() == UnaryExpr.Operator.MINUS) {
            return isFloating(value.asUnaryExpr().getExpression());
        }
        return LocalTypes.typeOf(value).filter(FLOATING_TYPES::contains).isPresent();
    }

    // Переменная типа BigDecimal, new BigDecimal(...), BigDecimal.ZERO, BigDecimal.valueOf(...)
    public boolean insideObjectEquality(MethodCallExpr call) {
        return call.findAncestor(MethodDeclaration.class).filter(MethodCalls::overridesObjectEquals).isPresent();
    }

    public boolean isNormalized(Expression expression) {
        Expression value = Nodes.unwrap(expression);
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
        if (value instanceof MethodCallExpr method && method.getNameAsString().equals("setScale")
                && method.getScope().filter(this::isBigDecimal).isPresent()) {
            return true;
        }
        if (value.isFieldAccessExpr() && MethodCalls.isType(value.asFieldAccessExpr().getScope(), BIG_DECIMAL)) {
            return true;
        }
        if (value.isMethodCallExpr()
                && value.asMethodCallExpr().getScope()
                .filter(scope -> MethodCalls.isType(scope, BIG_DECIMAL))
                .isPresent()) {
            return true;
        }
        return LocalTypes.typeOf(value).filter(BIG_DECIMAL::equals).isPresent();
    }
}
