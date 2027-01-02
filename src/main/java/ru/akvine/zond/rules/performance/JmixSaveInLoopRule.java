package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.Jmix;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class JmixSaveInLoopRule extends AbstractRule {
    private static final Set<String> WRITE_METHODS = Set.of("save", "remove");
    private static final String SAVE_CONTEXT = "SaveContext";
    private static final Pattern SAVE_CONTEXT_NAME = Pattern.compile("(?i).*savecontext.*|^context$");

    @Override
    public String code() {
        return RuleCodes.JMIX_SAVE_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сохранение и удаление через DataManager на каждом шаге цикла";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> Jmix.isDataManagerCall(call, WRITE_METHODS) && !savesContext(call))
                .filter(CodeContexts::isRepeatedOverData)
                .filter(call -> !CodeContexts.isStartup(call) && !Jmix.isBatchOrSingleStep(call))
                .filter(call -> IterationBounds.repetitionBound(call).orElse(Long.MAX_VALUE) > 1)
                .map(call -> repeatedWrite(sourceFile, call))
                .toList();
    }

    private Violation repeatedWrite(SourceFile source, MethodCallExpr call) {
        String operation = "dataManager." + call.getNameAsString() + "(...)";
        if (TestClasses.isFixture(source, call)) {
            return violation(source, call, "В тесте " + operation + " вызывается по одному разу на элемент."
                    + " Для больших наборов тестовых данных проверьте время подготовки и очистки.")
                    .withConfidence(Confidence.SUSPICION);
        }
        boolean transactional = TransactionScopes.enclosingCallback(call).isPresent()
                || !CodeContexts.isDeferred(call) && call.findAncestor(MethodDeclaration.class)
                .flatMap(TransactionalAnnotations::transactionOf)
                .filter(annotation -> !TransactionalAnnotations.supportsOnly(annotation)).isPresent();
        String cost = transactional
                ? "Даже в общей транзакции возможны повторные обращения к БД."
                : "Без общей транзакции возможны отдельные транзакции и запросы для каждого элемента.";
        return violation(source, call, operation + " вызывается в цикле. " + cost
                + " Проверьте возможность накопить изменения в SaveContext и сохранить их одной операцией.");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    // Сохранение готовой пачки изменений в цикле - это уже разбиение на части, а не запись по одной
    private boolean savesContext(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (argument instanceof MethodCallExpr update && update.getArguments().size() == 1
                && (update.getNameAsString().equals("saving") || update.getNameAsString().equals("removing"))
                && update.getScope().filter(Expression::isObjectCreationExpr)
                .filter(scope -> scope.asObjectCreationExpr().getType().getNameAsString().equals(SAVE_CONTEXT)).isPresent()) {
            return LocalTypes.typeOf(update.getArgument(0)).filter(Jmix::isCollection).isPresent();
        }
        return LocalTypes.typeOf(argument).map(SAVE_CONTEXT::equals)
                .orElseGet(() -> SAVE_CONTEXT_NAME.matcher(argument.toString()).matches());
    }
}
