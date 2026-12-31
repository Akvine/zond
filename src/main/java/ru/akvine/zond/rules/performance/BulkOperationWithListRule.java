package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Стоимость группового сравнения зависит от обеих коллекций и от направления поиска. */
@Component
public class BulkOperationWithListRule extends AbstractRule {
    private static final Set<String> SEARCH_IN_ARGUMENT = Set.of("removeAll", "retainAll");
    private static final String CONTAINS_ALL = "containsAll";

    @Override
    public String code() {
        return RuleCodes.BULK_OPERATION_WITH_LIST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный линейный поиск в removeAll, retainAll, containsAll и Collections.disjoint";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        BulkCollections inputs = new BulkCollections(List.of(sourceFile));
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            String method = call.getNameAsString();
            boolean disjoint = method.equals("disjoint") && call.getArguments().size() == 2
                    && LibrarySymbols.on(call, "java.util.Collections");
            if (!disjoint && (call.getArguments().size() != 1 || call.getScope().isEmpty()
                    || !SEARCH_IN_ARGUMENT.contains(method) && !CONTAINS_ALL.equals(method))) {
                continue;
            }
            if (TestClasses.isInside(call) || ConstantValues.isUnreachable(call, null)
                    || LazyPipeline.insideDormantCallback(call)) {
                continue;
            }
            Expression left = disjoint ? call.getArgument(0) : call.getScope().orElseThrow();
            Expression right = call.getArgument(disjoint ? 1 : 0);
            BulkCollections.Kind first = inputs.kind(left, call, 0);
            BulkCollections.Kind second = inputs.kind(right, call, 0);
            if (!first.many() || !second.many() || !linear(method, first, second)) {
                continue;
            }
            violations.add(violation(sourceFile, call.getName(), message(method, left, right, first)));
        }
        return violations;
    }

    /** В Collections.disjoint сначала проверяется, реализует ли первый аргумент Set. */
    public static boolean linear(String method, BulkCollections.Kind first, BulkCollections.Kind second) {
        if (method.equals("disjoint")) {
            if (first == BulkCollections.Kind.LINEAR_SET || first == BulkCollections.Kind.SET) {
                return first.linear();
            }
            return second == BulkCollections.Kind.LINEAR_SET || first.linear() && second.linear();
        }
        return CONTAINS_ALL.equals(method) ? first.linear() : second.linear();
    }

    public static String message(String method, Expression left, Expression right, BulkCollections.Kind receiver) {
        String cost = method + "() может выполнять линейный поиск для каждого элемента. В худшем случае это O(N×M).";
        if (method.equals("disjoint")) {
            return cost + " Для проверки пересечения постройте индекс по одному набору и проверьте элементы второго."
                    + " Убедитесь, что сохраняются правила сравнения.";
        }
        String advice = " Если допустимо сравнение по equals и hashCode, подготовьте HashSet для поиска.";
        if (left.isNameExpr() && right.isNameExpr()) {
            String a = left.asNameExpr().getNameAsString();
            String b = right.asNameExpr().getNameAsString();
            String example = CONTAINS_ALL.equals(method) ? "new HashSet<>(" + a + ").containsAll(" + b + ")"
                    : a + "." + method + "(new HashSet<>(" + b + "))";
            advice += " Например, " + example + ".";
        }
        if (method.equals("removeAll") && receiver == BulkCollections.Kind.SET) {
            cost += " Для множества направление обхода может зависеть от размеров аргументов.";
        }
        return cost + advice;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
