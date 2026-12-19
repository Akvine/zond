package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class RepeatedGrowthCopyRule extends AbstractRule {
    private static final Set<String> COLLECTIONS = Set.of("ArrayList", "LinkedList", "Vector", "ArrayDeque");
    private static final Set<String> ADDITIONS = Set.of("add", "addAll", "addFirst", "addLast", "offer",
            "offerFirst", "offerLast", "push");
    private static final Set<String> REMOVALS = Set.of("clear", "remove", "removeAll", "removeIf", "retainAll",
            "removeFirst", "removeLast", "poll", "pollFirst", "pollLast", "pop", "setSize");

    @Override
    public String code() {
        return RuleCodes.REPEATED_GROWTH_COPY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторное копирование растущего массива или коллекции в цикле";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (AssignExpr assignment : sourceFile.nodesOf(AssignExpr.class)) {
            if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                continue;
            }
            Expression value = Nodes.unwrap(assignment.getValue());
            Expression target = assignment.getTarget();
            if (value instanceof MethodCallExpr call && isArrayCopy(call)
                    && AccumulatorLoop.find(assignment, target).filter(loop -> growsArray(loop, call)).isPresent()) {
                violations.add(violation(sourceFile, call.getName(),
                        "Массив '" + Nodes.text(target) + "' копируется при каждом расширении. При добавлении"
                                + " равных порций суммарная стоимость достигает O(N²). Выделите итоговый массив"
                                + " заранее или увеличивайте ёмкость геометрически и учитывайте заполненную длину"));
            }
            if (value instanceof ObjectCreationExpr copy && isCollectionCopy(copy)
                    && AccumulatorLoop.find(assignment, target).filter(loop -> growsCollection(loop, copy)).isPresent()) {
                violations.add(violation(sourceFile, copy,
                        "В цикле заново копируется растущая коллекция '" + Nodes.text(target) + "'. При добавлении"
                                + " по одному элементу это O(N²). Если промежуточные снимки не нужны, накапливайте"
                                + " элементы в одной коллекции и копируйте её один раз после цикла"));
            }
        }
        return violations;
    }

    private boolean isArrayCopy(MethodCallExpr call) {
        int arguments = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "copyOf" -> arguments == 2 || arguments == 3;
            case "copyOfRange" -> (arguments == 3 || arguments == 4)
                    && IterationBounds.nonNegative(call.getArgument(1)) == 0;
            default -> false;
        };
    }

    private boolean growsArray(AccumulatorLoop loop, MethodCallExpr call) {
        int sizeIndex = call.getNameAsString().equals("copyOf") ? 1 : 2;
        if (!loop.refersTo(call.getArgument(0))
                || !(Nodes.unwrap(call.getArgument(sizeIndex)) instanceof BinaryExpr size)
                || size.getOperator() != BinaryExpr.Operator.PLUS || !JavaApiTypes.staticOwner(call, "java.util.Arrays")) {
            return false;
        }
        return loop.isArrayLength(size.getLeft()) && isIncrement(loop, size.getRight())
                || loop.isArrayLength(size.getRight()) && isIncrement(loop, size.getLeft());
    }

    // Копирование при удвоении длины суммарно линейно. Выделяем только шаг-константу или размер очередного блока.
    private boolean isIncrement(AccumulatorLoop loop, Expression step) {
        return IterationBounds.nonNegative(step) > 0
                || Nodes.unwrap(step) instanceof FieldAccessExpr block && block.getNameAsString().equals("length")
                && !loop.refersTo(block.getScope()) && !AccumulatorLoop.isKnownEmpty(block.getScope());
    }

    private boolean isCollectionCopy(ObjectCreationExpr copy) {
        String name = copy.getType().getNameAsString();
        return copy.getArguments().size() == 1 && COLLECTIONS.contains(name)
                && copy.getAnonymousClassBody().isEmpty() && LibraryTypes.isType(copy.getType(), "java.util." + name);
    }

    private boolean growsCollection(AccumulatorLoop loop, ObjectCreationExpr copy) {
        return loop.refersTo(copy.getArgument(0))
                && loop.hasCall(ADDITIONS, call -> addsElements(loop, call) && !Branches.areExclusive(call, copy))
                && !loop.hasCall(REMOVALS, loop::isReceiver);
    }

    private boolean addsElements(AccumulatorLoop loop, MethodCallExpr call) {
        if (!loop.isReceiver(call) || call.getArguments().isEmpty() || loop.hasSizeLimit(call)) {
            return false;
        }
        if (!call.getNameAsString().equals("addAll")) {
            return true;
        }
        Expression items = call.getArgument(call.getArguments().size() - 1);
        return !loop.refersTo(items) && !AccumulatorLoop.isKnownEmpty(items);
    }
}
