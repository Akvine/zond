package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.ExecutorContexts;
import ru.akvine.zond.rules.support.ExecutorCreations;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.regex.Pattern;

@Component
public class ExecutorWithoutMdcRule extends AbstractRule implements ProjectRule {
    private static final Pattern CONTEXT_AWARE = Pattern.compile("(?i)mdc|contextaware|contextpropagat|tracing|traceable");

    @Override
    public String code() {
        return RuleCodes.EXECUTOR_WITHOUT_MDC_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет пулы потоков, созданные без передачи MDC-контекста в задачи";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        // Проект сам ничего не кладет в MDC (Nacos, библиотеки): передавать в потоки пула нечего
        boolean applicationWrites = sourceFiles.stream().filter(file -> !ExecutionSources.test(file))
                .anyMatch(this::fillsContext);
        if (!applicationWrites && sourceFiles.stream().noneMatch(this::fillsContext)) {
            return List.of();
        }
        return sourceFiles.stream().filter(file -> applicationWrites || ExecutionSources.test(file))
                .flatMap(file -> checkFile(file).stream()).toList();
    }

    private boolean fillsContext(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream().anyMatch(ExecutorContexts::writes);
    }

    private List<Violation> checkFile(SourceFile sourceFile) {
        return sourceFile.nodesOf(Expression.class).stream()
                .filter(ExecutorCreations::creates)
                .filter(creation -> !isContextAware(creation))
                .filter(creation -> !TestClasses.isFixture(sourceFile, creation) || fillsContext(sourceFile))
                .filter(creation -> !ExecutorContexts.independentOrDecorated(sourceFile, creation))
                .map(creation -> violation(sourceFile, creation,
                        ExecutorCreations.describe(creation) + " без видимой передачи MDC. Если задачи связаны"
                                + " с запросом, проверьте копирование и восстановление контекста логирования"
                                + " при выполнении каждой задачи, в том числе через TaskDecorator.")
                        .withConfidence(Confidence.SUSPICION))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // new MdcThreadPoolExecutor(...), new ContextAwareExecutor(...): передача контекста зашита в сам пул
    private boolean isContextAware(Expression creation) {
        return creation.isObjectCreationExpr()
                && CONTEXT_AWARE.matcher(creation.asObjectCreationExpr().getType().getNameAsString()).find();
    }
}
