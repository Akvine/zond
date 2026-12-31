package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryOptions;
import ru.akvine.zond.rules.support.QuerySettingHistory;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.RepositoryFetch;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Результаты, которые добавляют сущности в контекст текущей транзакции. */
public final class ContextReads {
    private static final Set<String> FACTORIES = Set.of("createQuery", "createSelectionQuery", "createNativeQuery",
            "createNamedQuery");
    private static final Set<String> EXECUTIONS = Set.of("getResultStream", "stream", "scroll", "getResultList", "list");
    public static final Set<String> PAGES = Set.of("Page", "Slice", "List", "Collection", "Window", "Iterable");
    private static final Set<String> SCALARS = Set.of("Long", "Integer", "String", "Double", "BigDecimal",
            "Boolean", "Object", "Tuple", "UUID", "Short", "Number", "LocalDate", "LocalDateTime");
    private final ProjectClasses classes;
    private final QueryOptions options;
    private final OffsetProgress progress;
    private final Map<Node, List<MethodCallExpr>> settings = new IdentityHashMap<>();
    private final MethodCallExpr caller;
    private final Map<Node, Expression> arguments;

    public record Read(MethodCallExpr call, MethodCallExpr source, Expression manager, Node loop, String name,
                       List<MethodCallExpr> returned) {
        public Read(MethodCallExpr call, MethodCallExpr source, Expression manager, Node loop, String name) {
            this(call, source, manager, loop, name, List.of());
        }

        public Read through(List<MethodCallExpr> path) {
            return new Read(call, source, manager, loop, name, List.copyOf(path));
        }

        public boolean stream() {
            return loop == null;
        }
    }

    public ContextReads(ProjectClasses classes, MethodDeclaration method, OffsetProgress progress) {
        this(classes, method, progress, null, Map.of());
    }

    public ContextReads(ProjectClasses classes, MethodDeclaration method, OffsetProgress progress,
                        MethodCallExpr caller, Map<Node, Expression> arguments) {
        this.classes = classes;
        this.caller = caller;
        this.arguments = arguments;
        this.progress = progress;
        this.options = new QueryOptions(method);
    }

    public static List<MethodCallExpr> calls(MethodDeclaration method) {
        return method.findAll(MethodCallExpr.class, call -> Nodes.invocationOwner(call).orElse(null) == method);
    }

    public void index(List<MethodCallExpr> calls) {
        Map<Node, Map<Object, QuerySettingHistory>> queries = new IdentityHashMap<>();
        for (MethodCallExpr call : calls) {
            if (call.getScope().isEmpty() || call.getArguments().isEmpty()
                    || !Evidence.named(call, "setFirstResult", "setParameter")) {
                continue;
            }
            Node root = options.root(call.getScope().get());
            Object key = call.getNameAsString().equals("setFirstResult") ? null
                    : ConstantValues.evaluate(call.getArgument(0)).orElse(call.getArgument(0));
            queries.computeIfAbsent(root, ignored -> new HashMap<>())
                    .computeIfAbsent(key, ignored -> new QuerySettingHistory(root))
                    .add(call, QuerySettingHistory.Action.SET);
        }
        if (queries.isEmpty()) {
            return;
        }
        for (MethodCallExpr call : calls) {
            if (call.getScope().isPresent() && EXECUTIONS.contains(call.getNameAsString())) {
                Map<Object, QuerySettingHistory> histories = queries.get(options.root(call.getScope().get()));
                if (histories != null) {
                    for (QuerySettingHistory history : histories.values()) {
                        history.add(call, QuerySettingHistory.Action.EXECUTE);
                    }
                }
            }
        }
        for (Map<Object, QuerySettingHistory> histories : queries.values()) {
            for (QuerySettingHistory history : histories.values()) {
                for (QuerySettingHistory.Use use : history.uses()) {
                    settings.computeIfAbsent(use.execution(), ignored -> new ArrayList<>()).add(use.setting());
                }
            }
        }
    }

    public ContextCursor cursor(MethodCallExpr call) {
        return new ContextCursor(caller == null ? call : caller, progress, arguments);
    }

    public Read at(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = call.getScope().get();
        String operation = call.getNameAsString();
        if (EXECUTIONS.contains(operation) && call.getArguments().isEmpty()
                && options.root(scope) instanceof MethodCallExpr query && FACTORIES.contains(query.getNameAsString())) {
            return query(call, query);
        }
        if (!(operation.startsWith("stream") || operation.startsWith("read") || operation.startsWith("get")
                || operation.startsWith("find") || operation.startsWith("query") || operation.startsWith("list")
                || operation.startsWith("scroll") || operation.startsWith("search") || SpringDataTypes.receiver(scope))
                || !SpringDataTypes.receiver(scope) && !Repositories.isRepositoryCall(call)) {
            return null;
        }
        ClassOrInterfaceDeclaration repo = RepositoryEntities.repositoryOf(scope, classes).orElse(null);
        if (repo != null && Repositories.storeOf(List.of(repo)) != Repositories.Store.TRANSACTIONAL) {
            return null;
        }
        List<MethodDeclaration> overloads = repo == null ? List.of() : RepositoryFetch.selected(call, repo);
        boolean stream = operation.startsWith("stream") || operation.equals("scroll");
        if (!overloads.isEmpty()) {
            Type result = overloads.getFirst().getType();
            String type = LocalTypes.typeName(result);
            stream = type.equals("Stream") || type.equals("ScrollableResults");
            if (!stream && !PAGES.contains(type) || overloads.stream().anyMatch(candidate ->
                    !candidate.getType().equals(result) || !managedResult(candidate.getType()))) {
                return null;
            }
        }
        String label = Nodes.receiverLabel(scope) + "." + operation + "(...)";
        if (stream) {
            return new Read(cursor(call).site(), call, null, null, label);
        }
        return pages(call, label);
    }

    public boolean managedResult(Type result) {
        return LibraryTypes.argument(result, 0).filter(this::scalar).isEmpty();
    }

    public boolean scalar(Type type) {
        return type.isPrimitiveType() || type.isArrayType() || SCALARS.contains(LocalTypes.typeName(type))
                || type.toClassOrInterfaceType().flatMap(classes::resolve).filter(owner -> !RelationMappings.entity(owner)).isPresent();
    }

    public static boolean pageObject(Expression argument) {
        return LocalTypes.typeOf(argument).filter(Set.of("Pageable", "PageRequest", "Page", "Slice")::contains).isPresent();
    }

    public Read pages(MethodCallExpr call, String label) {
        ContextCursor cursor = cursor(call);
        boolean paged = false;
        for (Expression argument : call.getArguments()) {
            Expression value = cursor.actual(argument);
            if (value instanceof MethodCallExpr factory) {
                PageOffset offset = PageOffset.of(factory);
                if (offset != null) {
                    paged = true;
                    Node loop = cursor.advancing(offset.value(), offset.next());
                    if (loop != null) {
                        return new Read(cursor.site(), call, null, loop, label);
                    }
                }
                paged |= factory.getNameAsString().equals("ofSize");
            }
            paged |= pageObject(argument);
        }
        if (!paged) {
            return null;
        }
        for (Expression argument : call.getArguments()) {
            Node loop = cursor.advancing(argument, pageObject(argument));
            if (loop != null) {
                return new Read(cursor.site(), call, null, loop, label);
            }
        }
        return null;
    }

    public Read query(MethodCallExpr call, MethodCallExpr query) {
        Expression manager = query.getScope().orElse(null);
        if (manager == null || !WriteCommands.manager(manager) || query.getArguments().size() < 2
                || !query.getArgument(1).isClassExpr() || scalar(query.getArgument(1).asClassExpr().getType())) {
            return null;
        }
        String label = Nodes.receiverLabel(manager) + "." + query.getNameAsString() + "(...)." + call.getNameAsString() + "()";
        ContextCursor cursor = cursor(call);
        manager = cursor.actual(manager);
        MethodCallExpr limit = options.effective(call, null);
        if (Evidence.named(call, "getResultStream", "stream", "scroll")) {
            if (limit != null && !limit.getArguments().isEmpty()
                    && IterationBounds.isSmallBound(IterationBounds.nonNegative(limit.getArgument(0)))) {
                return null;
            }
            return new Read(cursor.site(), call, manager, null, label);
        }
        for (MethodCallExpr option : settings.getOrDefault(call, List.of())) {
            int position = option.getNameAsString().equals("setParameter") ? 1 : 0;
            if (option.getArguments().size() <= position) {
                continue;
            }
            Node loop = cursor.advancing(option.getArgument(position), false);
            if (loop != null) {
                return new Read(cursor.site(), call, manager, loop, label);
            }
        }
        return null;
    }
}
