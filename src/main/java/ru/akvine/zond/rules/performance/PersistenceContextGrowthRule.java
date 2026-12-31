package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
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
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.List;

@Component
public class PersistenceContextGrowthRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.PERSISTENCE_CONTEXT_GROWTH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет накопление управляемых сущностей при постраничном или потоковом чтении в одной транзакции";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        OffsetProgress progress = new OffsetProgress(sources);
        ProjectClasses classes = ProjectClasses.of(sources);
        CallGraph graph = CallGraph.of(sources);
        ContextDelegates delegates = new ContextDelegates(graph, classes, progress);
        DataSteps steps = new DataSteps(sources);
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (method.isPrivate() || method.isStatic() || method.getBody().isEmpty()) {
                    continue;
                }
                AnnotationExpr tx = TransactionalAnnotations.findEffective(method).orElse(null);
                if (tx == null || TransactionalAnnotations.excludesTransaction(tx)) {
                    continue;
                }
                ContextReads reads = new ContextReads(classes, method, progress);
                List<MethodCallExpr> calls = ContextReads.calls(method);
                reads.index(calls);
                for (MethodCallExpr call : calls) {
                    ContextReads.Read read = reads.at(call);
                    if (read == null && !graph.targetsOf(call).isEmpty()) {
                        read = delegates.read(call);
                    }
                    if (read == null || !RepeatedExecutions.active(call) || CodeContexts.isDeferred(call)) {
                        continue;
                    }
                    ContextRelease release = new ContextRelease(graph, read);
                    Node end = read.stream() ? new ContextStreams(graph, release).traversal(call)
                            : release.page() ? null : read.loop();
                    if (end != null) {
                        findings.add(report(source, method, read, end, release.conditional(), tx, steps));
                        break;
                    }
                }
            }
        }
        return findings;
    }

    public Violation report(SourceFile file, MethodDeclaration method, ContextReads.Read read, Node end,
                            boolean conditional, AnnotationExpr tx, DataSteps steps) {
        String kind = read.stream() ? "Потоковое чтение '" + read.name() + "'" : "Постраничный обход таблицы";
        String message = kind + " в методе '" + method.getNameAsString()
                + "' может удерживать управляемые сущности до конца транзакции. При этом память растет с объёмом данных."
                + " Проверьте размер контекста и стоимость повторного поиска изменений при flush."
                + " Рассмотрите проекцию, отдельные транзакции для порций или entityManager.clear()"
                + " после сохранения необходимых изменений.";
        if (conditional) {
            message += " Очистка зависит от условия. Проверьте, как часто оно выполняется на реальных данных.";
        }
        Violation finding = violation(file, read.stream() ? read.call() : read.loop(), message);
        if (conditional || TransactionalAnnotations.supportsOnly(tx)) {
            finding = finding.withConfidence(Confidence.SUSPICION);
        }
        if (!explainPaths()) {
            return finding;
        }
        steps.add(method.getName(), "Транзакционная граница");
        if (!read.stream()) {
            steps.add(end, "Переход между страницами");
        }
        if (read.call() != read.source()) {
            steps.add(read.call(), "Вызов метода чтения");
        }
        steps.add(read.source(), "Загрузка сущностей");
        if (read.stream()) {
            steps.add(end, "Потребление потока");
        }
        return steps.finish(finding);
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
