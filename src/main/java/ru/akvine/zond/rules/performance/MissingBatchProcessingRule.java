package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.WriteCommands.Kind;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class MissingBatchProcessingRule extends AbstractRule implements ProjectRule {
    private final int targetJava;

    public MissingBatchProcessingRule() {
        this(0);
    }

    @Autowired
    public MissingBatchProcessingRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.MISSING_BATCH_PROCESSING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет поштучную запись через JDBC, JdbcClient, JdbcTemplate, Hibernate и JPA, в том числе пакет размером в одну строку";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        CallGraph graph = CallGraph.of(sources);
        RepeatedExecutions repeated = new RepeatedExecutions(graph, targetJava, DatabaseIterations::overData);
        WriteCommands commands = new WriteCommands(graph);
        CallbackLoops callbacks = new CallbackLoops(targetJava);
        DataSteps steps = new DataSteps(sources);
        List<Violation> results = new ArrayList<>();
        for (SourceFile file : sources) {
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (!WriteCommands.candidate(call) || !RepeatedExecutions.active(call)) {
                    continue;
                }
                if (call.getNameAsString().equals("batchUpdate") && WriteBatches.explicitOne(call)) {
                    results.add(report(file, call, Kind.UNIT_SIZE, null, steps));
                    continue;
                }
                Kind kind = commands.command(call);
                if (kind == null || DatabasePartitions.bindsChunk(call) || DatabasePartitions.consumesBatch(call)) {
                    continue;
                }
                if (kind == Kind.FORWARDED) {
                    commands.forwarded(call, repeated).ifPresent(origin ->
                            results.add(report(file, call, kind, origin, steps)));
                    continue;
                }
                MethodCallExpr callback = kind == Kind.STATEMENT ? WriteCommands.enclosingJdbc(call.getScope().orElseThrow()) : null;
                MethodCallExpr site = callback == null ? call : callback;
                boolean direct = repeated.repeated(site);
                RepeatedExecutions.Origin origin = direct ? null : repeated.throughCaller(site).orElse(null);
                if (origin != null || direct) {
                    results.add(report(file, call, kind, origin, steps));
                }
            }
            for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                if (!WriteReferences.candidate(reference) || !RepeatedExecutions.active(reference)
                        || DatabasePartitions.consumesBatch(reference)) {
                    continue;
                }
                MethodCallExpr operation = callbacks.operation(reference).orElse(null);
                if (operation != null && callbacks.mayRepeat(reference)) {
                    Kind kind = WriteReferences.command(reference, operation);
                    if (kind != null) {
                        results.add(report(file, reference, kind, null, steps));
                    }
                }
            }
        }
        return results;
    }

    public Violation report(SourceFile file, Expression call, Kind kind, RepeatedExecutions.Origin origin, DataSteps steps) {
        String name = call instanceof MethodReferenceExpr ref ? ref.getIdentifier() : call.asMethodCallExpr().getNameAsString();
        String operation = call instanceof MethodReferenceExpr reference ? "'" + Nodes.referenceLabel(reference) + "'"
                : "'" + Nodes.receiverLabel(call.asMethodCallExpr().getScope().orElseThrow()) + "." + name + "(...)'";
        String where = origin == null ? " при обходе данных" : " при обходе данных в '" + origin.place() + "'";
        String detail = switch (kind) {
            case BATCH -> " В пакете по одной строке. Накапливайте несколько строк перед отправкой и обработайте остаток.";
            case MANAGED -> " Изменения могут быть отложены до flush или объединены."
                    + " Проверьте фактический размер пакета и необходимость вызова для уже управляемых объектов.";
            case STATEMENT, FORWARDED -> " Возможна отдельная команда SQL для каждого элемента."
                    + " Проверьте, можно ли собрать строки через addBatch() и отправить их одним executeBatch().";
            case QUERY -> " Запрос на изменение выполняется отдельно для каждого элемента."
                    + " Проверьте возможность общего запроса с учётом каскадов и состояния контекста.";
            case TEMPLATE -> " Возможна отдельная команда SQL для каждого элемента."
                    + " Для пакетной записи рассмотрите JdbcTemplate.batchUpdate(...).";
            case UNIT_SIZE -> " Размер пакета равен единице. Увеличьте его, если драйвер поддерживает пакетную запись.";
        };
        boolean recovery = (origin == null ? call : origin.site()).findAncestor(CatchClause.class).isPresent();
        if (recovery) {
            detail = " Запись выполняется при обработке ошибки. Проверьте стоимость при массовых сбоях."
                    + " Учитывайте, что для отдельных задач может требоваться независимая фиксация результата.";
        }
        List<FindingEvidence.Origin> path = new ArrayList<>();
        if (origin != null) {
            AnalysisCoverage.origin(origin.site()).ifPresent(path::add);
            for (Node intermediate : origin.intermediate()) {
                AnalysisCoverage.origin(intermediate).ifPresent(path::add);
            }
        }
        path.add(FindingEvidence.Origin.at(file.path(), call));
        FindingEvidence.Kind basis = origin == null ? FindingEvidence.Kind.INDIVIDUAL : FindingEvidence.Kind.CALL_CHAIN;
        Violation finding = violation(file, DataSteps.location(call), operation + where + "." + detail)
                .withEvidence(FindingEvidence.at(DataSteps.location(call), basis, path));
        if (recovery || kind == Kind.MANAGED || origin != null && !origin.exact()) {
            finding = finding.withConfidence(Confidence.SUSPICION);
        }
        if (!explainPaths()) {
            return finding;
        }
        if (kind != Kind.UNIT_SIZE) {
            Node start = origin == null ? Loops.enclosingIteration(call).orElse(call) : origin.site();
            if (start != call) {
                steps.add(start, "Повторение при обработке данных");
            }
        }
        if (origin != null) {
            for (Node intermediate : origin.intermediate()) {
                steps.add(intermediate, "Передача элемента на запись");
            }
        }
        steps.add(call, "Вызов " + name + "(...)");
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
