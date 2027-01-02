package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.MapperCalls;
import ru.akvine.zond.rules.support.MapperStatements;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OperationReachability;
import ru.akvine.zond.rules.support.Repositories;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Один поиск от повторяющегося выражения до выполняемой команды. Экземпляр принадлежит месту вызова. */
public final class RepositoryOperation {
    private final CallGraph graph;
    private final MapperCalls mappers;
    private final int maxDepth;
    private MapperStatements.Command command;

    public RepositoryOperation(CallGraph graph, MapperCalls mappers, int maxDepth) {
        this.graph = graph;
        this.mappers = mappers;
        this.maxDepth = maxDepth;
    }

    public String advice(String defaultAdvice) {
        if (command == null) {
            return defaultAdvice;
        }
        return ". Проверьте число SQL-команд для разных ключей с учётом кеша сессии и пакетного режима MyBatis."
                + " Рассмотрите запрос по набору ключей или пакетную запись.";
    }

    public Violation complete(Violation finding, boolean explain) {
        if (command == null) {
            return finding;
        }
        Confidence confidence = command.conditional() || finding.confidence() == Confidence.SUSPICION
                ? Confidence.SUSPICION : Confidence.PROBABLE;
        Violation risk = finding.withConfidence(confidence);
        if (!explain) {
            return risk;
        }
        List<Violation.Step> steps = new ArrayList<>();
        steps.add(new Violation.Step(finding.file(), finding.line(), "Поэлементный вызов", 0));
        finding.evidence().origins().forEach(origin ->
                steps.add(new Violation.Step(origin.file(), origin.line(), "Вызов по цепочке", 0)));
        String action = command.conditional() ? "Одна из возможных команд MyBatis" : "Команда MyBatis";
        steps.add(new Violation.Step(command.file(), command.line(), action, 0));
        return risk.withSteps(List.copyOf(steps));
    }

    public Optional<LoopOperation> describe(MethodCallExpr call) {
        command = mappers.find(call);
        if (command != null) {
            return Optional.of(new LoopOperation("Команда MyBatis '" + describeCall(call) + "' в цикле",
                    Confidence.PROBABLE));
        }
        boolean repository = graph.operations().repositoryAccess(call);
        if (repository && maxDepth > 0) {
            // Реальный DAO может делегировать запрос другому объекту. Сохраняем точный адрес операции.
            for (MethodDeclaration target : graph.targetsOf(call)) {
                if (target.getBody().isPresent()) {
                    Optional<CallChains.Found> path = findOperation(call, target);
                    if (path.isPresent()) {
                        return Optional.of(through(call, path.get()));
                    }
                }
            }
        }
        if (repository || DatabaseIterations.repeatedSql(call, graph.operations())) {
            // Репозиторий, опознанный только по имени объекта (параметр лямбды repository без типа), - не улика
            // уровня "подтверждено"
            return Optional.of(new LoopOperation(
                    operationName(call) + " '" + describeCall(call) + "' в цикле",
                    DatabaseIterations.repeatedSql(call, graph.operations()) || Repositories.isRepositoryByType(call)
                            ? Confidence.CONFIRMED : Confidence.PROBABLE));
        }

        Optional<CallChains.Found> callback = CallChains.callbackOperation(graph, call, maxDepth,
                edge -> false, this::describeRepositoryCall);
        if (callback.isPresent()) {
            return Optional.of(new LoopOperation(
                    "Вызов '" + call.getNameAsString() + "(...)' в цикле выполняет обработчик из "
                            + callback.get().chain() + " с операцией БД '" + callback.get().operation() + "'",
                    Confidence.PROBABLE, callback));
        }

        // enrich(order) в цикле, а запрос к БД - внутри enrich или еще глубже
        for (MethodDeclaration target : graph.repeatedTargets(call)) {
            Optional<CallChains.Found> found = findOperation(call, target);
            if (found.isPresent()) {
                return Optional.of(through(call, found.get()));
            }
        }
        return Optional.empty();
    }

    public LoopOperation through(MethodCallExpr call, CallChains.Found path) {
        String entry = graph.operations().repositoryAccess(call) ? describeCall(call) : call.getNameAsString();
        return new LoopOperation("Вызов '" + entry + "(...)' в цикле приводит к операции с БД '"
                + path.operation() + "' (через вызов " + path.chain() + ")",
                path.confidence(graph.isExact(call)), Optional.of(path));
    }

    public Optional<LoopOperation> describe(MethodReferenceExpr reference) {
        String operation = reference.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> ((MethodCallExpr) parent).getNameAsString())
                .orElse("обработки данных");
        command = mappers.find(reference);
        if (command != null) {
            return Optional.of(new LoopOperation("Вызов MyBatis по ссылке '" + Nodes.referenceLabel(reference)
                    + "' в операции " + operation + "(...)", Confidence.PROBABLE));
        }
        List<MethodDeclaration> targets = MethodReferences.targets(reference, graph.classes());
        if (Repositories.isRepositoryReference(reference) && graph.operations().effects().mayAccessDatabase(targets)) {
            return Optional.of(new LoopOperation(
                    "Обращение к репозиторию по ссылке '" + Nodes.referenceLabel(reference) + "' в операции " + operation + "(...)",
                    Confidence.PROBABLE));
        }
        for (MethodDeclaration target : targets) {
            Optional<CallChains.Found> found = findOperation(reference, target);
            if (found.isPresent()) {
                return Optional.of(new LoopOperation(
                        "Ссылка на метод '" + Nodes.referenceLabel(reference) + "' в операции " + operation + "(...) обращается к"
                                + " репозиторию '" + found.get().operation() + "' (через вызов " + found.get().chain() + ")",
                        Confidence.PROBABLE, found));
            }
        }
        return Optional.empty();
    }

    public Optional<CallChains.Found> findOperation(Node site, MethodDeclaration target) {
        ForwardedBatches batches = new ForwardedBatches(graph, site, target, maxDepth);
        OperationReachability paths = new OperationReachability(site,
                (step, node) -> command == null || mappers.possible(site, step, node));
        return CallChains.operationFrom(graph, paths, target, maxDepth, edge -> BatchQueries.covers(edge.site(), graph),
                node -> describeRepositoryCall(node).filter(operation -> !batches.covers(node)
                        && !(node instanceof MethodCallExpr call && BatchQueries.covers(call, graph))),
                DatabaseIterations::excluded);
    }

    public Optional<String> describeRepositoryCall(Node node) {
        command = null;
        if (node instanceof MethodCallExpr call) {
            command = mappers.find(call);
            if (command != null) {
                return Optional.of("MyBatis " + describeCall(call));
            }
            command = mappers.callback(call);
            if (command != null) {
                return Optional.of("MyBatis " + Nodes.referenceLabel(mappers.reference(call)));
            }
            if (graph.operations().repositoryAccess(call) || DatabaseIterations.repeatedSql(call, graph.operations())) {
                return Optional.of(describeCall(call));
            }
        }
        return Optional.empty();
    }

    public String operationName(MethodCallExpr call) {
        return graph.operations().executesSql(call) ? "Операция с БД" : "Обращение к репозиторию";
    }

    public String describeCall(MethodCallExpr call) {
        return call.getScope().map(receiver -> Nodes.receiverLabel(receiver) + ".").orElse("") + call.getNameAsString();
    }
}
