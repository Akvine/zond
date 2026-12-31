package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.MaterializedResults;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;

@Component
public class IntermediateCollectionRule extends AbstractRule {
    private static final String FIRST = "findFirst() с прежней обработкой пустого результата и null";
    private static final String COUNT = "count() с учётом того, что результат имеет тип long";

    public record Question(Node site, String method, String alternative) {
    }

    @Override
    public String code() {
        return RuleCodes.INTERMEDIATE_COLLECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет промежуточный список или массив из потока, собранный только ради одного обращения";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!materializes(call) || call.getScope().isEmpty()) {
                continue;
            }
            Expression input = call.getScope().orElseThrow();
            if (!IterationBounds.isStream(input) || TestClasses.isInside(call)) {
                continue;
            }
            Expression read = MaterializedResults.use(call, true);
            if (read == null) {
                continue;
            }
            boolean array = call.getNameAsString().equals("toArray");
            Question question = array ? arrayQuestion(read) : listQuestion(read, input);
            if (question == null || ConstantValues.isUnreachable(call, null) || LazyPipeline.insideDormantCallback(call)
                    || IterationBounds.isSmallSource(input) || GuardedSize.smallSource(input, call)
                    || MaterializedResults.visibleEffects(input)) {
                continue;
            }
            String result = array ? "Массив" : "Список";
            violations.add(violation(sourceFile, question.site(), result + " создаётся только для " + question.method()
                    + ". Можно избежать хранения всех элементов. Рассмотрите " + question.alternative()
                    + ". Сохраните порядок, обработку null и необходимые побочные эффекты."));
        }
        return violations;
    }

    public static boolean materializes(MethodCallExpr call) {
        int arguments = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "toList" -> arguments == 0;
            case "toArray" -> arguments == 0 || arguments == 1 && call.getArgument(0).isMethodReferenceExpr();
            case "collect" -> arguments == 1 && MaterializedResults.listCollector(call.getArgument(0));
            default -> false;
        };
    }

    public static Question listQuestion(Expression read, Expression input) {
        MethodCallExpr call = MaterializedResults.receiverCall(read);
        if (call == null) {
            return null;
        }
        int count = call.getArguments().size();
        String name = call.getNameAsString();
        String suggestion = switch (name) {
            case "size" -> count == 0 ? COUNT : null;
            case "isEmpty" -> count == 0 ? "noneMatch(...) с исходным условием" : null;
            case "contains" -> count == 1 ? "anyMatch(...) с тем же критерием равенства" : null;
            case "stream" -> count == 0 ? "продолжение исходного потока" : null;
            case "get" -> count == 1 && IterationBounds.nonNegative(call.getArgument(0)) == 0 ? FIRST : null;
            case "getFirst" -> count == 0 ? FIRST : null;
            case "forEach" -> count == 1 && !MaterializedResults.writes(call.getArgument(0))
                    && !MaterializedResults.touchesOwner(input, call.getArgument(0))
                    ? "forEachOrdered(...) без промежуточного списка" : null;
            default -> null;
        };
        return suggestion == null ? null : new Question(call.getName(), name + "(...)", suggestion);
    }

    public static Question arrayQuestion(Expression read) {
        Node parent = read.getParentNode().orElse(null);
        if (parent instanceof FieldAccessExpr field && field.getScope() == read && field.getNameAsString().equals("length")) {
            return new Question(field.getName(), "чтения длины", COUNT);
        }
        if (parent instanceof ArrayAccessExpr access && access.getName() == read
                && IterationBounds.nonNegative(access.getIndex()) == 0
                && !(access.getParentNode().orElse(null) instanceof AssignExpr assignment && assignment.getTarget() == access)
                && !(access.getParentNode().orElse(null) instanceof UnaryExpr)) {
            return new Question(access, "чтения первого элемента", FIRST);
        }
        return null;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }
}
