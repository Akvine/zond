package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Результат compareTo сравнивают с 1 или -1. Метод обязан вернуть только знак: у строк, дат и перечислений
 * это разность, и "больше" там бывает равно 7, а не 1.
 */
@Component
public class CompareToEqualsOneRule extends AbstractRule {
    private static final Set<String> COMPARE_TO = Set.of("compareTo", "compareToIgnoreCase");
    private static final String COMPARE = "compare";

    // У этих типов compareTo по документации возвращает ровно -1, 0 или 1
    private static final Set<String> EXACT_TYPES = Set.of("BigDecimal", "BigInteger");
    // Числовые обертки сравнивают через Integer.compare и подобные: на деле там тоже ровно -1, 0 или 1
    private static final Set<String> NUMERIC_TYPES = Set.of(
            "Integer", "Long", "Double", "Float", "Boolean");

    @Override
    public String code() {
        return RuleCodes.COMPARE_TO_EQUALS_ONE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сравнение результата compareTo с ненулевой константой вместо проверки знака";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (BinaryExpr comparison : sourceFile.nodesOf(BinaryExpr.class)) {
            if (comparison.getOperator() == BinaryExpr.Operator.PLUS
                    && isOrderingCall(Nodes.unwrap(comparison.getLeft()))
                    && isOrderingCall(Nodes.unwrap(comparison.getRight()))) {
                violations.add(violation(sourceFile, comparison, "В '" + comparison
                        + "' складываются результаты сравнений. Их знаки могут взаимно погаситься."
                        + " Для последовательной сортировки используйте thenComparing").withLevel(ErrorLevel.MINOR));
                continue;
            }
            boolean equal = comparison.getOperator() == BinaryExpr.Operator.EQUALS;
            if (!equal && comparison.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
                continue;
            }
            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            Optional<Long> expected = expectedResult(left, right).or(() -> expectedResult(right, left));
            if (expected.isPresent()) {
                long value = expected.get();
                String advice = Math.abs(value) == 1 ? " Для проверки порядка используйте '"
                        + fix(equal, value > 0) + "'." : " Для проверки порядка сравните результат с нулём.";
                violations.add(violation(sourceFile, comparison, "Проверка '" + comparison
                        + "' зависит от точного значения " + value + ". Контракт сравнения гарантирует только знак."
                        + advice));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public Optional<Long> expectedResult(Expression candidate, Expression constant) {
        Expression value = candidate;
        if (value.isNameExpr()) {
            Optional<Expression> initial = LocalTypes.findInitializer(value).map(Nodes::unwrap);
            if (initial.filter(Expression::isMethodCallExpr).isEmpty() || LocalTypes.stableLocal(value).isEmpty()) {
                return Optional.empty();
            }
            value = initial.get();
        }
        if (!isCompare(value)) {
            return Optional.empty();
        }
        return ConstantValues.evaluate(constant).filter(Long.class::isInstance)
                .map(Long.class::cast).filter(number -> number != 0);
    }

    // Не смешиваем compareTo(T) с одноимёнными перегрузками, не связанными с Comparable.
    public boolean implicitComparable(MethodCallExpr call) {
        if (!call.getNameAsString().equals("compareTo")
                || !(call.findAncestor(TypeDeclaration.class).orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        for (ClassOrInterfaceType contract : owner.getImplementedTypes()) {
            if (!contract.getNameAsString().equals("Comparable")) {
                continue;
            }
            String target = LibraryTypes.argument(contract, 0).map(LocalTypes::typeName).orElse("Object");
            Optional<String> actual = LocalTypes.typeOf(call.getArgument(0));
            for (MethodDeclaration method : owner.getMethodsByName("compareTo")) {
                if (method.getParameters().size() == 1 && !method.isStatic()
                        && LocalTypes.typeName(method.getParameter(0).getType()).equals(target)
                        && (target.equals("Object") || actual.filter(target::equals).isPresent())) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isOrderingCall(Expression expression) {
        if (!(expression instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        return COMPARE_TO.contains(call.getNameAsString()) && call.getArguments().size() == 1
                || COMPARE.equals(call.getNameAsString()) && call.getArguments().size() == 2
                && (NUMERIC_TYPES.contains(call.getScope().get().toString())
                || LocalTypes.typeOf(call.getScope().get()).filter("Comparator"::equals).isPresent());
    }

    private boolean isCompare(Expression expression) {
        if (!expression.isMethodCallExpr()) {
            return false;
        }
        MethodCallExpr call = expression.asMethodCallExpr();
        Optional<Expression> scope = call.getScope();
        if (COMPARE_TO.contains(call.getNameAsString()) && call.getArguments().size() == 1) {
            if (scope.isEmpty() || scope.get().isThisExpr()) {
                return implicitComparable(call);
            }
            Optional<String> type = LocalTypes.typeOf(scope.get());
            return type.filter(name -> EXACT_TYPES.contains(name) || NUMERIC_TYPES.contains(name)).isEmpty();
        }
        // Integer.compare(a, b) возвращает ровно -1, 0 или 1; comparator.compare(a, b) - что угодно
        return COMPARE.equals(call.getNameAsString()) && call.getArguments().size() == 2 && scope.isPresent()
                && !NUMERIC_TYPES.contains(scope.get().toString());
    }

    private String fix(boolean equal, boolean greater) {
        if (equal) {
            return greater ? "> 0" : "< 0";
        }
        return greater ? "<= 0" : ">= 0";
    }
}
