package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

/**
 * Выполняется ли код в транзакции: по аннотации метода, по обратному вызову {@code TransactionTemplate},
 * по ручному управлению транзакцией либо по цепочке вызовов, которая вся идет через транзакцию
 */
@UtilityClass
public class TransactionScopes {
    private static final DataKey<Boolean> MANUAL_TRANSACTION = new DataKey<>() {};
    private static final int CALLER_DEPTH = 4;

    private static final Set<String> TEMPLATE_TYPES =
            Set.of("TransactionTemplate", "TransactionOperations", "TransactionalOperator");
    private static final Pattern TEMPLATE_NAME =
            Pattern.compile(".*(transaction|tx)(template|operations|operator)$", Pattern.CASE_INSENSITIVE);
    private static final Set<String> TEMPLATE_METHODS = Set.of("execute", "executeWithoutResult");

    // jdbi.inTransaction(...), dsl.transaction(...), helper.runInTransaction(...), doInTx(...)
    private static final Pattern CALLBACK_METHOD = Pattern.compile(
            "transaction|transactionResult|transactional|\\w*(In|With|Use|Within)(New)?(Transaction|Tx)\\w*"
                    + "|(in|use|with)(New)?(Transaction|Tx)\\w*");

    // Контейнер EJB открывает транзакцию на каждый метод такого бина
    private static final Set<String> CONTAINER_MANAGED = Set.of("Stateless", "Stateful", "MessageDriven");

    private static final String SET_AUTO_COMMIT = "setAutoCommit";
    private static final Set<String> MANUAL_START =
            Set.of("getTransaction", "beginTransaction", "createTransaction", "commit");
    private static final String BEGIN = "begin";
    private static final Pattern TRANSACTION_NAME = Pattern.compile(".*(transaction|tx)$", Pattern.CASE_INSENSITIVE);

    /**
     * @return вызов вида {@code transactionTemplate.execute(...)}, в лямбде или анонимном классе которого лежит
     * узел; пусто, если узел не в таком обратном вызове
     */
    public Optional<MethodCallExpr> enclosingCallback(Node node) {
        Node child = node;
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (child instanceof MethodReferenceExpr || child instanceof LambdaExpr && !(current instanceof MethodCallExpr)) {
                Optional<MethodCallExpr> template = TransactionCallbacks.invocation(child);
                if (template.isPresent()) {
                    return template;
                }
            }
            boolean isCallbackBody = child instanceof LambdaExpr || child instanceof ObjectCreationExpr;
            if (isCallbackBody
                    && current instanceof MethodCallExpr call
                    && isCallback(call)
                    && call.getArguments().contains(child)) {
                return Optional.of(call);
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /**
     * @return true, если метод сам задает транзакцию: аннотацией, как бин EJB либо вручную - через
     * setAutoCommit(false), getTransaction(...) или commit()
     */
    public boolean isTransactional(MethodDeclaration method) {
        Optional<AnnotationExpr> tx = TransactionalAnnotations.transactionOf(method);
        if (tx.isPresent() && !TransactionalAnnotations.supportsOnly(tx.get())) {
            return true;
        }
        return containerManaged(method) || hasManualTransaction(method);
    }

    public boolean containerManaged(MethodDeclaration method) {
        return method.getParentNode()
                .filter(TypeDeclaration.class::isInstance)
                .map(parent -> (TypeDeclaration<?>) parent)
                .filter(type -> Annotations.hasAny(type, CONTAINER_MANAGED))
                .isPresent();
    }

    /**
     * @return true, если код в этом месте выполняется в транзакции - своей либо открытой выше по цепочке вызовов
     */
    public boolean isInTransaction(Node node, CallGraph graph) {
        return isInTransaction(node, graph, CALLER_DEPTH);
    }

    public static boolean isInTransaction(Node node, CallGraph graph, int callerDepth) {
        return Nodes.enclosingCallable(node)
                .filter(MethodDeclaration.class::isInstance)
                .map(MethodDeclaration.class::cast)
                .filter(method -> !CodeContexts.isDeferred(node) || enclosingCallback(node).isPresent())
                .filter(method -> opensTransaction(node, method, graph)
                        || !CodeContexts.isDeferred(node) && enclosingCallback(node).isEmpty()
                                && isAlwaysInTransaction(
                                method, graph, Math.max(0, callerDepth), Collections.newSetFromMap(new IdentityHashMap<>())))
                .isPresent();
    }

    private boolean opensTransaction(Node node, MethodDeclaration method, CallGraph graph) {
        SpringContexts.Scope scope = graph.contexts().of(method).at(node);
        if (!scope.established()) {
            return false;
        }
        if (scope != SpringContexts.Scope.DECLARATIVE || containerManaged(method)) {
            return true;
        }
        return graph.callsTo(method).stream().allMatch(call -> throughProxy(call.site(), method));
    }

    public boolean isAsync(MethodDeclaration method) {
        if (Annotations.has(method, "Async")) {
            return true;
        }
        if (!method.isPublic() || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        if (Annotations.has(owner, "Async")) {
            return true;
        }
        return ProjectDeclarations.of(method).ancestors(owner).stream()
                .anyMatch(type -> Annotations.has(type, "Async")
                        || type.getMethodsByName(method.getNameAsString()).stream()
                                .anyMatch(m -> Annotations.has(m, "Async") && MethodSignatures.overrides(method, m)));
    }

    // Локальная ссылка на this сохраняет способ вызова. Внедрённая ссылка на прокси отличается.
    public boolean selfCall(MethodCallExpr site) {
        Expression scope = receiver(site);
        return scope == null
                || scope.isThisExpr() && scope.asThisExpr().getTypeName().isEmpty();
    }

    // Учитываем цепочку локальных ссылок и final-поля. При перезаписи происхождение неизвестно.
    private Expression receiver(MethodCallExpr site) {
        Expression scope = site.getScope().map(Nodes::unwrap).orElse(null);
        for (int i = 0; i < 6 && scope != null && (scope.isNameExpr() || scope.isFieldAccessExpr()); i++) {
            if (!(LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator v)
                    || v.getInitializer().isEmpty()) {
                break;
            }
            if (v.getParentNode().orElse(null) instanceof FieldDeclaration f) {
                if (!f.isFinal()
                        || scope.isFieldAccessExpr()
                                && !scope.asFieldAccessExpr().getScope().isThisExpr()) {
                    break;
                }
            } else if (Nodes.enclosingCallable(site).stream()
                    .flatMap(m -> m.findAll(AssignExpr.class).stream())
                    .anyMatch(a -> LocalTypes.findDeclaration(a.getTarget()).orElse(null) == v)) {
                break;
            }
            scope = Nodes.unwrap(v.getInitializer().get());
        }
        return scope;
    }

    // Вызов своего метода обходит Spring-прокси: даже @Async и REQUIRES_NEW при нем не срабатывают.
    public boolean throughProxy(MethodCallExpr site, MethodDeclaration target) {
        if (target.isPrivate() || target.isStatic()) {
            return false;
        }
        Expression scope = receiver(site);
        if (scope == null || scope.isThisExpr() || scope.isSuperExpr() || scope.isObjectCreationExpr()) {
            return false;
        }
        // Вызов через конкретный класс требует переопределяемого метода. Интерфейс допускает
        // JDK-прокси.
        if (target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && (target.isFinal() || owner.isFinal())
                && LocalTypes.typeOf(scope)
                        .filter(owner.getNameAsString()::equals)
                        .isPresent()) {
            return false;
        }
        return true;
    }

    /** NESTED оставляет то же соединение и ставит точку сохранения в текущей транзакции. */
    public boolean leavesTransaction(MethodCallExpr site, MethodDeclaration target) {
        return throughProxy(site, target)
                && (isAsync(target)
                        || TransactionalAnnotations.findEffective(target)
                                .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation)
                                .filter(mode -> !"NESTED".equals(mode))
                                .isPresent());
    }

    // transactionTemplate.execute(status -> ...), new TransactionTemplate(manager).executeWithoutResult(...)
    public boolean isCallback(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (CALLBACK_METHOD.matcher(name).matches()) {
            return true;
        }
        return TEMPLATE_METHODS.contains(name)
                && call.getScope().filter(TransactionScopes::isTemplate).isPresent();
    }

    private boolean isTemplate(Expression scope) {
        return LocalTypes.isAnyOf(scope, TEMPLATE_TYPES, () -> TEMPLATE_NAME
                .matcher(MethodCalls.receiverName(scope))
                .matches());
    }

    public boolean hasManualTransaction(MethodDeclaration method) {
        // Один и тот же вызывающий метод встречается на многих путях графа вызовов.
        // Результат принадлежит его дереву и не переносится на следующий запуск.
        synchronized (method) {
            if (method.containsData(MANUAL_TRANSACTION)) {
                return method.getData(MANUAL_TRANSACTION);
            }
        }
        boolean manual = findManualTransaction(method);
        synchronized (method) {
            method.setData(MANUAL_TRANSACTION, manual);
        }
        return manual;
    }

    public boolean findManualTransaction(MethodDeclaration method) {
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (!MANUAL_START.contains(name) && !SET_AUTO_COMMIT.equals(name) && !BEGIN.equals(name)) {
                continue;
            }
            if (Nodes.enclosingCallable(call).orElse(null) != method || CodeContexts.isDeferred(call)) {
                continue;
            }
            if (MANUAL_START.contains(name)) {
                return true;
            }
            if (SET_AUTO_COMMIT.equals(name)
                    && call.getArguments().size() == 1
                    && call.getArgument(0).isBooleanLiteralExpr()
                    && !call.getArgument(0).asBooleanLiteralExpr().getValue()) {
                return true;
            }
            // transaction.begin(), em.getTransaction().begin()
            if (BEGIN.equals(name)
                    && call.getScope()
                            .filter(scope -> TRANSACTION_NAME
                                            .matcher(MethodCalls.receiverName(scope))
                                            .matches()
                                    || MANUAL_START.contains(MethodCalls.receiverName(scope)))
                            .isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Транзакция действует на всю цепочку вызовов, а не только на прямого вызывающего
     *
     * @return true, если каждая цепочка вызовов метода проходит через транзакцию
     */
    private boolean isAlwaysInTransaction(
            MethodDeclaration method, CallGraph graph, int depth, Set<MethodDeclaration> seen) {
        List<CallGraph.Call> callers = graph.callsTo(method);
        // Метод без вызовов в проекте вызывает кто-то снаружи; замкнутая цепочка транзакцию не открывает
        if (depth == 0 || !seen.add(method)) {
            return false;
        }
        try {
            if (callers.isEmpty()) {
                return graph.templateCallbacks().coversReferences(method, graph);
            }
            if (graph.templateCallbacks().hasIncoming(method)
                    && !graph.templateCallbacks().coversReferences(method, graph)) {
                return false;
            }
            boolean ownTransaction = graph.contexts().of(method).entry() == SpringContexts.Scope.DECLARATIVE;
            return callers.stream().allMatch(call -> {
                // Каждый вход проверяется отдельно. Внешний вызов создаёт свою границу,
                // а вызов через this должен унаследовать транзакцию конкретного вызывающего.
                if (ownTransaction && throughProxy(call.site(), method)) {
                    return true;
                }
                if (leavesTransaction(call.site(), method)) {
                    return false;
                }
                Optional<MethodCallExpr> callback = enclosingCallback(call.site());
                if (callback.isPresent()) {
                    return graph.contexts().of(call.caller()).at(call.site()).established();
                }
                return !CodeContexts.isDeferred(call.site())
                        && (opensTransaction(call.site(), call.caller(), graph)
                                || isAlwaysInTransaction(call.caller(), graph, depth - 1, seen));
            });
        } finally {
            // Две ветки могут иметь общего вызывающего. Рекурсия замыкается только внутри текущего пути.
            seen.remove(method);
        }
    }
}
