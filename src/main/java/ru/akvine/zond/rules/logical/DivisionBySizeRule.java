package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NonEmptyLists;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class DivisionBySizeRule extends AbstractRule implements ProjectRule {
    private static final Set<String> SIZE_METHODS = Set.of("size", "length", "count");
    @Override
    public String code() {
        return RuleCodes.DIVISION_BY_SIZE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет деление на размер коллекции без проверки на пустоту";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        NonEmptyInputs inputs = new NonEmptyInputs(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            for (BinaryExpr division : source.nodesOf(BinaryExpr.class)) {
                if ((division.getOperator() == BinaryExpr.Operator.DIVIDE
                        || division.getOperator() == BinaryExpr.Operator.REMAINDER)
                        && !TestClasses.isInside(division) && dividesByUncheckedSize(division, inputs)) {
                    violations.add(describe(source, division));
                }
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

    private Violation describe(SourceFile file, BinaryExpr division) {
        if (progressCallback(division)) {
            return violation(file, division, "Доля прогресса '" + division + "' использует текущий размер списка."
                    + " События публикуются из фонового задания. Проверьте, может ли список опустеть"
                    + " между отправкой и обработкой события.").withConfidence(Confidence.SUSPICION);
        }
        return violation(file, division, "В выражении '" + division + "' размер может быть нулевым."
                + " Для целых чисел возникнет ArithmeticException, для чисел с плавающей точкой возможны"
                + " NaN или бесконечность. Обработайте пустой набор отдельно.");
    }

    private boolean progressCallback(BinaryExpr division) {
        MethodDeclaration method = division.findAncestor(MethodDeclaration.class).orElse(null);
        if (method == null || !method.getNameAsString().equals("progress") || !method.isAnnotationPresent("Override")
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration task)
                || task.getExtendedTypes().stream().noneMatch(type -> type.getNameAsString().equals("BackgroundTask"))) {
            return false;
        }
        return task.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("publish")
                && call.getScope().flatMap(LocalTypes::typeOf).filter("TaskLifeCycle"::equals).isPresent()).isPresent();
    }

    private boolean dividesByUncheckedSize(BinaryExpr division, NonEmptyInputs inputs) {
        Expression divisor = Nodes.unwrap(division.getRight());
        Expression initial = LocalTypes.stableLocal(divisor).flatMap(variable -> variable.getInitializer())
                .map(Nodes::unwrap).orElse(divisor);
        if (!(initial instanceof MethodCallExpr call) || !SIZE_METHODS.contains(call.getNameAsString())
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Expression collection = Nodes.unwrap(call.getScope().get());
        if (call.getNameAsString().equals("size") && (NonEmptyLists.proven(collection, call)
                || EnumCollectionSize.nonEmpty(collection) || EnumCollectionSize.fixedNonEmpty(collection)
                || LocalTypes.stableLocal(collection).flatMap(variable -> variable.getInitializer())
                .filter(EnumCollectionSize::fixedNonEmpty).isPresent())) {
            return false;
        }
        Node sizeVariable = divisor == initial ? null : LocalTypes.findDeclaration(divisor).orElse(null);
        if (sizeVariable != null && Guards.isProven(division, (test, truth) ->
                test instanceof BinaryExpr comparison && MinimumLength.atLeast(comparison, truth,
                        subject -> LocalTypes.findDeclaration(subject).orElse(null) == sizeVariable, 1, true), ignored -> false)) {
            return false;
        }
        Node origin = LocalTypes.findDeclaration(collection).orElse(null);
        if (!(collection instanceof NameExpr name) || !InclusiveArrayBound.stable(origin)) {
            return true;
        }
        return !Guards.isProven(call, (test, truth) -> nonEmpty(test, truth, name, call), ignored -> false)
                && !(call.getNameAsString().equals("size") && inputs.proven(collection, call));
    }

    private boolean nonEmpty(Expression test, boolean truth, NameExpr collection, MethodCallExpr size) {
        if (test instanceof MethodCallExpr call) {
            return call.getNameAsString().equals(truth ? "isNotEmpty" : "isEmpty")
                    && (call.getScope().filter(collection::equals).isPresent() && call.getArguments().isEmpty()
                    || call.getArguments().size() == 1 && call.getArgument(0).equals(collection));
        }
        return test instanceof BinaryExpr comparison
                && MinimumLength.atLeast(comparison, truth, size::equals, 1, true);
    }
}
