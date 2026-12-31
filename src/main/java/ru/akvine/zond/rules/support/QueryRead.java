package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Set;
import java.util.regex.Pattern;

/** Какую работу успел выполнить источник до начала обработки результата на стороне клиента. */
public record QueryRead(MethodCallExpr query, QueryWindow window, Source source, MethodCallExpr terminal,
                        boolean zeroJdbcLimit) {
    public QueryRead(MethodCallExpr query, QueryWindow window, Source source, MethodCallExpr terminal) {
        this(query, window, source, terminal, false);
    }

    public QueryRead(MethodCallExpr query, QueryWindow window, Source source) {
        this(query, window, source, null);
    }

    private static final Pattern NAME = Pattern.compile("^(find|get|read|select|query|search|list|load|fetch)([A-Z].*)?$");
    private static final Pattern REACTIVE = Pattern.compile(
            "Reactive\\w*Repository|\\w*ReactiveRepository|R2dbcRepository|CoroutineCrudRepository");
    private static final Set<String> ROWS = Set.of("List", "ArrayList", "Set", "HashSet", "Collection", "Iterable",
            "SortedSet", "LinkedList", "LinkedHashSet", "Page", "Slice", "Streamable");
    private static final Set<String> BUFFERS = Set.of("collectList", "collectSortedList", "collectMap",
            "collectMultimap", "collect", "buffer", "cache", "toList", "toArray");
    private static final Set<String> FILES = Set.of("lines", "newBufferedReader", "readAllLines", "readString",
            "newInputStream", "readAllBytes", "list", "walk", "find");
    private static final Set<String> CLIENTS = Set.of("EntityManager", "JdbcTemplate", "JdbcOperations",
            "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations", "JdbcClient", "Session", "DataSource",
            "SqlSession", "Connection", "MongoTemplate", "MongoOperations", "DSLContext",
            "DataManager", "UnconstrainedDataManager");
    private static final Set<String> FILE_READERS = Set.of("FileInputStream", "FileReader", "RandomAccessFile");
    private static final Set<String> STORAGE = Set.of("Repository", "Mapper", "RepositoryDefinition");

    public enum Source {
        DATABASE, FILE, COLLECTED_STREAM, DIRECT
    }

    public static QueryRead inspect(MethodCallExpr call) {
        return inspect(call, false);
    }

    /** Позиция уже проверена как аргумент-коллекция. Для вложенного запроса требуется тип репозитория. */
    public static QueryRead collectionInput(MethodCallExpr call) {
        return inspect(call, true);
    }

    public static QueryRead inspect(MethodCallExpr call, boolean collection) {
        String name = call.getNameAsString();
        if (call.getScope().isEmpty() || !NAME.matcher(name).matches()
                || !candidate(call) && !(collection && Repositories.isRepositoryByType(call))) {
            return null;
        }
        boolean repository = repository(call);
        if (!repository && !possibleDelegate(call)
                || ConstantValues.isUnreachable(call, null) || LazyPipeline.insideDormantCallback(call)) {
            return null;
        }
        Expression scope = call.getScope().orElseThrow();
        TypeDeclaration<?> owner = owner(scope);
        if (!repository && owner == null) {
            return null;
        }
        MethodDeclaration method = QueryTargets.method(call, owner);
        QueryWindow window = QueryWindow.of(call, method);
        if (window == QueryWindow.RESTRICTED) {
            return null;
        }
        if (repository && (method != null && isCursor(method) || reactive(call))) {
            return buffered(call) ? new QueryRead(call, window, Source.COLLECTED_STREAM) : null;
        }
        if (method != null && !returnsRows(method)) {
            return null;
        }
        if (method != null && method.getBody().isPresent() && Queries.find(method).isEmpty()) {
            QueryDelegates.Result result = QueryDelegates.of(method);
            if (result != null) {
                if (result.window() == QueryWindow.RESTRICTED) {
                    return null;
                }
                return new QueryRead(call, result.window(), Source.DATABASE, result.terminal(), result.zeroJdbcLimit());
            }
            if (repository && readsFile(method)) {
                return new QueryRead(call, window, Source.FILE);
            }
            if (inMemory(method)) {
                return null;
            }
        }
        if (!repository || owner != null && !storage(owner, method)) {
            return null;
        }
        return new QueryRead(call, window, Source.DATABASE);
    }

    public static boolean returnsRows(MethodDeclaration method) {
        return ROWS.contains(LocalTypes.typeName(method.getType()));
    }

    public static boolean possibleDelegate(MethodCallExpr call) {
        String name = call.getNameAsString();
        return name.startsWith("find") || name.startsWith("list") || name.startsWith("load")
                || name.startsWith("query") || name.startsWith("fetch") || name.startsWith("search")
                || name.startsWith("get") && name.contains("By");
    }

    public static boolean repository(MethodCallExpr call) {
        return Repositories.isRepositoryCall(call) || call.getScope().filter(SpringDataTypes::receiver).isPresent();
    }

    public static boolean candidate(MethodCallExpr call) {
        if (call.getNameAsString().equals("findAll")) {
            return true;
        }
        Node current = call;
        while (current.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            current = parent;
        }
        Node parent = current.getParentNode().orElse(null);
        return parent instanceof VariableDeclarator || parent instanceof ObjectCreationExpr
                || parent instanceof AssignExpr assignment && assignment.getValue() == current
                || parent instanceof MethodCallExpr next && (next.getScope().orElse(null) == current
                || Evidence.named(next, "min", "max", "isEmpty", "isNotEmpty", "unmodifiableList",
                        "unmodifiableCollection", "synchronizedList", "copyOf"));
    }

    public static TypeDeclaration<?> owner(Expression scope) {
        TypeDeclaration<?> type = Types.projectType(scope).orElse(null);
        if (type != null) {
            return type;
        }
        return LibraryTypes.declared(scope).flatMap(declared -> declared.toClassOrInterfaceType())
                .flatMap(named -> ProjectDeclarations.of(named).find(named.getNameWithScope(), named)).orElse(null);
    }

    public static boolean storage(TypeDeclaration<?> owner, MethodDeclaration method) {
        if (method != null && method.getBody().isPresent()
                && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> concrete) {
            owner = concrete;
        }
        if (Annotations.hasAny(owner, STORAGE) || SpringDataTypes.repository(owner)
                || method != null && Queries.find(method).isPresent()
                || owner.getFields().stream().anyMatch(field -> CLIENTS.contains(LocalTypes.typeName(field.getElementType())))) {
            return true;
        }
        if (!(owner instanceof ClassOrInterfaceDeclaration type)) {
            return false;
        }
        return type.getExtendedTypes().stream().anyMatch(parent -> Repositories.isRepository(parent.getNameAsString())
                || parent.getNameAsString().endsWith("Mapper"));
    }

    public static boolean readsFile(MethodDeclaration method) {
        return method.findFirst(MethodCallExpr.class, call -> FILES.contains(call.getNameAsString())
                && LibrarySymbols.on(call, "java.nio.file.Files")).isPresent()
                || method.findFirst(ObjectCreationExpr.class, creation -> FILE_READERS.contains(
                        creation.getType().getNameAsString()) && LibraryTypes.compatible(creation.getType(),
                        "java.io." + creation.getType().getNameAsString())).isPresent();
    }

    public static boolean inMemory(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1
                || !(method.getBody().get().getStatement(0) instanceof ReturnStmt result)) {
            return false;
        }
        Expression value = result.getExpression().map(Nodes::unwrap).orElse(null);
        if (value instanceof ObjectCreationExpr copy && LinearSources.collectionType(copy.getType())) {
            if (copy.getArguments().isEmpty()) {
                return true;
            }
            value = copy.getArgument(0);
        }
        for (int step = 0; step < 8 && value instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "of", "emptyList", "emptySet", "singleton", "singletonList")
                    && (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set")
                    || LibrarySymbols.on(call, "java.util.Collections"))) {
                return true;
            }
            if (call.getNameAsString().equals("copyOf") && call.getArguments().size() == 1
                    && (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set"))) {
                value = call.getArgument(0);
            } else if (Evidence.named(call, "toList", "collect", "map", "filter", "stream", "parallelStream",
                    "values", "keySet", "entrySet", "sorted", "distinct")) {
                value = call.getScope().map(Nodes::unwrap).orElse(null);
            } else {
                return false;
            }
        }
        return value != null && (value.isNameExpr() || value.isFieldAccessExpr())
                && (LinearSources.isCollection(value) || LinearSources.isMap(value));
    }

    public static boolean isCursor(MethodDeclaration method) {
        String name = LocalTypes.typeName(method.getType());
        return name.equals("Stream") || name.equals("Flux") || name.equals("Flowable");
    }

    public static boolean reactive(MethodCallExpr call) {
        if (!call.getNameAsString().equals("findAll")) {
            return false;
        }
        if (call.getScope().map(Types::hierarchy).stream().flatMap(Set::stream)
                .anyMatch(name -> REACTIVE.matcher(name).matches())) {
            return true;
        }
        MethodCallExpr current = call;
        for (int step = 0; step < 16; step++) {
            MethodCallExpr next = StreamDemand.nextCall(current);
            if (next == null) {
                break;
            }
            if (Evidence.named(next, "collectList", "collectSortedList", "collectMultimap", "collectMap", "blockLast")) {
                return true;
            }
            current = next;
        }
        Node parent = current.getParentNode().orElse(null);
        if (parent instanceof ReturnStmt) {
            return Nodes.enclosingCallable(current).filter(owner -> owner instanceof MethodDeclaration method
                    && isCursor(method)).isPresent();
        }
        return parent instanceof VariableDeclarator variable && LocalTypes.typeName(variable.getType()).equals("Flux");
    }

    public static boolean buffered(MethodCallExpr call) {
        MethodCallExpr current = call;
        for (int step = 0; step < 16; step++) {
            MethodCallExpr next = StreamDemand.nextCall(current);
            if (next == null || Evidence.named(next, "take", "limit", "takeUntil", "takeWhile", "next", "first",
                    "bufferTimeout", "window", "windowTimeout")) {
                return false;
            }
            if (BUFFERS.contains(next.getNameAsString())) {
                return !next.getNameAsString().equals("buffer") || next.getArguments().isEmpty();
            }
            current = next;
        }
        return false;
    }
}
