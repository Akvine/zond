package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.DataSteps;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.ListEffects;
import ru.akvine.zond.rules.support.iteration.ListMutation;
import ru.akvine.zond.rules.support.iteration.TraversedInput;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class CollectionModificationInForEachRule extends AbstractRule implements ProjectRule {
    private static final String SILENT_SKIP = " Если удалён предпоследний элемент, обход может завершиться молча"
            + " и последний элемент останется необработанным.";
    private int targetJava;

    @Value("${zond.scan.target-java:0}")
    public void setTargetJava(int targetJava) {
        this.targetJava = targetJava;
    }

    @Override
    public String code() {
        return RuleCodes.COLLECTION_MODIFICATION_IN_FOR_EACH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет изменения коллекции во время обхода в for-each, обработчике или потоке данных";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        for (SourceFile source : sources) {
            Scan scan = new Scan(source, new ListEffects(sources), steps);
            for (ForEachStmt loop : source.nodesOf(ForEachStmt.class)) {
                scan.inspect(loop, loop.getBody(), loop.getIterable(), true);
            }
            for (LambdaExpr callback : source.nodesOf(LambdaExpr.class)) {
                if (callback.getBody().findFirst(MethodCallExpr.class, ListEffects::potential).isPresent()) {
                    scan.callback(callback);
                }
            }
            for (MethodReferenceExpr callback : source.nodesOf(MethodReferenceExpr.class)) {
                if (TraversedInput.structural(callback)) {
                    scan.callback(callback);
                }
            }
            scan.issues.sort(Comparator.comparingInt(Violation::line));
            violations.addAll(scan.issues);
        }
        return violations;
    }

    public final class Scan {
        private final SourceFile source;
        private final ListEffects effects;
        private final DataSteps steps;
        private final Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Violation> issues = new ArrayList<>();

        public Scan(SourceFile source, ListEffects effects, DataSteps steps) {
            this.source = source;
            this.effects = effects;
            this.steps = steps;
        }

        public void callback(Expression function) {
            for (DataTraversal traversal : DataCallbacks.applications(function, targetJava)) {
                MethodCallExpr call = traversal.operation();
                if (traversal.kind() != DataTraversal.Kind.ELEMENT || LazyPipeline.dormant(call)) {
                    continue;
                }
                Expression input = TraversedInput.collection(call);
                if (input != null) {
                    inspect(call, function, input, false);
                }
            }
        }

        public void inspect(Node traversal, Node body, Expression input, boolean loop) {
            if (body instanceof MethodReferenceExpr reference) {
                TraversedInput data = TraversedInput.of(input);
                if (data != null && data.same(reference)) {
                    report(traversal, input, reference, reference, reference.getIdentifier(), false);
                }
                return;
            }
            TraversedInput data = null;
            for (MethodCallExpr call : body.findAll(MethodCallExpr.class, ListEffects::potential)) {
                if (reported.contains(call) || Nodes.isInNestedScope(call, body)) {
                    continue;
                }
                for (ListMutation change : effects.changes(call)) {
                    if (data == null) {
                        data = TraversedInput.of(input);
                        if (data == null) {
                            return;
                        }
                    }
                    if (data.same(change) && (!loop || !Loops.endsIteration(call))) {
                        report(traversal, input, call, change.operation(), change.operation().getNameAsString(), loop);
                    }
                }
            }
        }

        public void report(Node traversal, Expression input, Node site, Node operation, String method, boolean loop) {
            if (!reported.add(site)) {
                return;
            }
            String name = Nodes.receiverLabel(input);
            String outcome = loop && method.equals("remove") ? SILENT_SKIP : "";
            String fix = method.startsWith("remove") ? " Для удаления используйте Iterator.remove() или removeIf()."
                    : " Перенесите изменение за пределы обхода или обойдите независимую копию.";
            Violation issue = violation(source, site, "Коллекция '" + name + "' изменяется методом " + method
                    + " во время обхода тех же данных. Возможен пропуск элементов или ConcurrentModificationException."
                    + outcome + fix);
            if (steps != null) {
                steps.add(traversal, "Начало обхода");
                if (site != operation) {
                    steps.add(site, "Вызов метода, получившего ту же коллекцию");
                }
                steps.add(operation, "Изменение данных во время обхода");
                issue = steps.finish(issue);
            }
            issues.add(issue);
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
