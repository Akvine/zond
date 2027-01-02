package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Loops;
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
            if ((value.isMethodCallExpr() || value.isNameExpr() || value.isArrayCreationExpr())
                    && Loops.enclosingIteration(assignment).isPresent()) {
                ArrayExpansion.Assessment assessment = ArrayExpansion.assess(assignment);
                if (assessment.step() != ArrayExpansion.Step.NONE) {
                    violations.add(arrayFinding(sourceFile, assignment, assessment));
                }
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

    public Violation arrayFinding(SourceFile source, AssignExpr write, ArrayExpansion.Assessment assessment) {
        Expression value = Nodes.unwrap(write.getValue());
        ArrayExpansion.Step growth = assessment.step();
        if (assessment.growth() == CountdownGrowth.INT_OVERFLOW || assessment.growth() == CountdownGrowth.LONG_OVERFLOW) {
            String minimum = assessment.growth() == CountdownGrowth.INT_OVERFLOW ? "Integer.MIN_VALUE" : "Long.MIN_VALUE";
            return violation(source, value instanceof MethodCallExpr call ? call.getName() : write,
                    "Повторное копирование массива '" + Nodes.text(write.getTarget()) + "' возможно только при "
                            + "переполнении начального значения обратного счётчика. Вычитание единицы из " + minimum
                            + " даёт максимальное положительное значение. При одинаковых положительных шагах "
                            + "суммарная стоимость копирования достигает O(N²). Проверьте размер перед вычитанием.")
                    .withConfidence(Confidence.SUSPICION);
        }
        String condition = growth == ArrayExpansion.Step.PARAMETER
                ? "При положительном постоянном шаге" : "При добавлении равных порций";
        Violation finding = violation(source, value instanceof MethodCallExpr call ? call.getName() : write,
                "Массив '" + Nodes.text(write.getTarget()) + "' копируется при каждом расширении. " + condition
                        + " суммарная стоимость достигает O(N²). Выделите итоговый массив заранее или увеличивайте"
                        + " ёмкость геометрически и учитывайте заполненную длину");
        return growth == ArrayExpansion.Step.PARAMETER ? finding.withConfidence(Confidence.SUSPICION) : finding;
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
