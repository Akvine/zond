package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class FlushInLoopRule extends AbstractRule implements ProjectRule {
    private static final Set<String> FLUSH_METHODS = Set.of("flush", "saveAndFlush", "saveAllAndFlush");
    private final int targetJava;

    public FlushInLoopRule() {
        this(0);
    }

    @Autowired
    public FlushInLoopRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.FLUSH_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный flush контекста JPA при обработке отдельных строк";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> results = new ArrayList<>();
        ProjectClasses classes = ProjectClasses.of(sources);
        RepeatedExecutions repeated = new RepeatedExecutions(CallGraph.of(sources), targetJava, DatabaseIterations::overData);
        DataSteps steps = new DataSteps(sources);
        for (SourceFile file : sources) {
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (!FLUSH_METHODS.contains(call.getNameAsString()) || call.getScope().isEmpty()
                        || !RepeatedExecutions.active(call) || !persistence(call.getScope().get(), call.getNameAsString(), classes)
                        || batch(call)) {
                    continue;
                }
                RepeatedExecutions.Origin origin = repeated.repeated(call)
                        ? new RepeatedExecutions.Origin(call, "", true) : repeated.throughCaller(call).orElse(null);
                if (origin != null && !grouped(origin.site())) {
                    results.add(report(file, call, call.getNameAsString(), origin, steps));
                }
            }
            for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                if (reference.getIdentifier().equals("saveAndFlush") && RepeatedExecutions.active(reference)
                        && persistence(reference.getScope(), reference.getIdentifier(), classes)
                        && repeated.repeated(reference) && !DatabasePartitions.consumesBatch(reference)) {
                    results.add(report(file, reference, reference.getIdentifier(),
                            new RepeatedExecutions.Origin(reference, "", true), steps));
                }
            }
        }
        return results;
    }

    public static boolean persistence(Expression scope, String operation, ProjectClasses classes) {
        if (operation.equals("flush") && WriteCommands.manager(scope)) {
            return true;
        }
        Expression receiver = Nodes.unwrap(scope);
        if (receiver.isTypeExpr()) {
            String name = receiver.asTypeExpr().getType().asString();
            if (name.contains(".")) {
                return false;
            }
            return LocalTypes.findDeclaration(receiver, name).filter(SpringDataTypes::declaration).isPresent()
                    || LocalTypes.findDeclaration(receiver, name).isEmpty() && Repositories.isRepository(name);
        }
        if (SpringDataTypes.receiver(receiver)) {
            return RepositoryEntities.repositoryOf(receiver, classes)
                    .map(repo -> Repositories.storeOf(List.of(repo)) == Repositories.Store.TRANSACTIONAL).orElse(true);
        }
        String type = LocalTypes.typeOf(receiver).orElse("");
        return (type.isEmpty() || classes.find(type).isEmpty())
                && (Repositories.isRepository(type) || type.isEmpty() && Repositories.isRepository(Nodes.receiverLabel(receiver)));
    }

    public static boolean batch(MethodCallExpr call) {
        if (!Evidence.named(call, "saveAllAndFlush")) {
            return false;
        }
        return call.getArguments().size() != 1 || DatabasePartitions.consumesBatch(call)
                || !IterationBounds.atMostOne(call.getArgument(0));
    }

    public static boolean grouped(Node send) {
        Node iteration = Loops.enclosingIteration(send).orElse(null);
        return iteration != null && BatchIntervals.grouped(send, null, iteration);
    }

    public Violation report(SourceFile file, Expression site, String operation, RepeatedExecutions.Origin origin, DataSteps steps) {
        String where = origin.site() == site ? "при обходе данных" : "при обходе данных в '" + origin.place() + "'";
        String message = "'" + operation + "(...)' " + where + " синхронизирует контекст JPA с базой."
                + " Повторные проверки изменённых сущностей могут замедлить обработку и помешать пакетной записи."
                + " Проверьте, можно ли вызывать flush после группы строк.";
        Violation result = violation(file, DataSteps.location(site), message);
        if (!origin.exact()) {
            result = result.withConfidence(Confidence.SUSPICION);
        }
        if (!explainPaths()) {
            return result;
        }
        Node start = origin.site() == site ? Loops.enclosingIteration(site).orElse(site) : origin.site();
        if (start != site) {
            steps.add(start, "Повторение при обработке данных");
        }
        steps.add(site, "Синхронизация контекста JPA");
        return steps.finish(result);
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
