package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamChains;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionScopes;

/**
 * Контекст запроса в другом потоке. SecurityContextHolder и RequestContextHolder хранят данные в ThreadLocal
 * потока, который обрабатывает запрос. В @Async-методе, в задаче пула и в параллельном стриме работает другой
 * поток - там контекст пуст: пользователя нет, запроса нет.
 */
@Component
public class SecurityContextInAsyncRule extends AbstractRule implements ProjectRule {
    private static final String SECURITY_HOLDER = "SecurityContextHolder";
    private static final String REQUEST_HOLDER = "RequestContextHolder";
    private static final Set<String> HOLDER_READS =
            Set.of("getContext", "getRequestAttributes", "currentRequestAttributes");
    private static final String ASYNC = "Async";
    private static final String SCHEDULED = "Scheduled";
    private static final String THREAD = "Thread";
    // Лямбда, переданная этим методам, выполнится в другом потоке
    private static final Set<String> ASYNC_STARTS = Set.of(
            "submit",
            "execute",
            "schedule",
            "scheduleAtFixedRate",
            "scheduleWithFixedDelay",
            "invokeAll",
            "runAsync",
            "supplyAsync",
            "thenApplyAsync",
            "thenAcceptAsync",
            "thenRunAsync",
            "thenComposeAsync",
            "handleAsync",
            "whenCompleteAsync",
            "startVirtualThread");
    private static final Set<String> PARALLEL = Set.of("parallelStream", "parallel");
    private static final String DELEGATING = "DelegatingSecurityContext";
    private static final Set<String> CONTEXT_SETTERS =
            Set.of("setAuthentication", "setContext", "setRequestAttributes");
    private static final int MAX_DEPTH = 3;
    private static final String ADVICE = "; прочитайте нужные данные в потоке запроса и передайте их параметром либо"
            + " настройте передачу контекста: DelegatingSecurityContextAsyncTaskExecutor, TaskDecorator";

    @Override
    public String code() {
        return RuleCodes.SECURITY_CONTEXT_IN_ASYNC_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет чтение SecurityContextHolder и RequestContextHolder в @Async-методах,"
                + " задачах пула, задачах по расписанию и параллельных стримах: в другом потоке контекст пуст";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        Set<String> delegated = delegatedExecutors(sourceFiles);
        Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
        sourceFiles.forEach(sourceFile -> files.put(sourceFile.unit(), sourceFile));
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        Search search = new Search(CallGraph.of(sourceFiles), files, reported, violations, delegated);
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodCallExpr read : sourceFile.nodesOf(MethodCallExpr.class)) {
                if (!isHolderRead(read) || TestClasses.isInside(read) || isContextSetUp(read)) {
                    continue;
                }
                String holder = read.getScope().map(Object::toString).orElse("");
                Optional<String> place = asyncPlace(read, holder, delegated);
                if (place.isPresent() && reported.add(read)) {
                    violations.add(violation(sourceFile, read, message(holder, place.get(), "")));
                    continue;
                }
                // Чтение спрятано в методе, который вызывают из другого потока: currentUser() внутри @Async
                read.findAncestor(MethodDeclaration.class).ifPresent(reader -> reportCallers(reader, holder, search));
            }
        }
        violations.sort(Comparator.comparing((Violation found) -> found.file().toString())
                .thenComparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }

    /**
     * Все, что нужно для поиска вверх по вызовам
     *
     * @param files    файл по его дереву разбора: место вызова может лежать в другом файле
     * @param reported места, о которых уже сообщили
     */
    private record Search(
            CallGraph graph,
            Map<CompilationUnit, SourceFile> files,
            Set<Node> reported,
            List<Violation> violations,
            Set<String> delegated) {}

    // Передача контекста привязана к конкретному исполнителю и виду контекста.
    private Set<String> delegatedExecutors(List<SourceFile> files) {
        Set<String> names = new java.util.HashSet<>();
        for (SourceFile file : files) {
            for (MethodDeclaration bean : file.nodesOf(MethodDeclaration.class)) {
                Optional<AnnotationExpr> annotation = Annotations.find(bean, "Bean");
                if (annotation.isEmpty() || bean.getBody().isEmpty()) {
                    continue;
                }
                List<ReturnStmt> returns = bean.findAll(com.github.javaparser.ast.stmt.ReturnStmt.class);
                if (returns.isEmpty()
                        || returns.stream().anyMatch(r -> r.getExpression()
                                .filter(this::delegating)
                                .isEmpty())) {
                    continue;
                }
                List<Expression> explicit = AnnotationValues.expressions(annotation.get(), Set.of("name", "value"));
                if (explicit.isEmpty()) {
                    names.add(bean.getNameAsString());
                } else {
                    for (Expression n : explicit) {
                        if (n.isStringLiteralExpr()) {
                            names.add(n.asStringLiteralExpr().asString());
                        }
                    }
                }
            }
        }
        return names;
    }

    private boolean delegating(com.github.javaparser.ast.expr.Expression expr) {
        return expr instanceof ObjectCreationExpr c
                && c.getType().getNameAsString().startsWith(DELEGATING);
    }

    private boolean delegated(LambdaExpr lambda, Set<String> names) {
        if (!(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)) {
            return false;
        }
        Expression pool = call.getNameAsString().endsWith("Async")
                ? call.getArguments().size() == 2 ? call.getArgument(1) : null
                : call.getScope().orElse(null);
        if (pool == null) {
            return false;
        }
        return names.contains(pool.toString())
                || delegating(pool)
                || LocalTypes.findInitializer(pool).filter(this::delegating).isPresent()
                || LocalTypes.typeOf(pool).filter(t -> t.startsWith(DELEGATING)).isPresent();
    }

    // Идем вверх по вызовам: кто из другого потока добирается до метода, читающего контекст
    private void reportCallers(MethodDeclaration reader, String holder, Search search) {
        Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<MethodDeclaration> frontier = List.of(reader);
        for (int depth = 0; depth < MAX_DEPTH && !frontier.isEmpty(); depth++) {
            List<MethodDeclaration> next = new ArrayList<>();
            for (MethodDeclaration method : frontier) {
                for (CallGraph.Call call : search.graph().callsTo(method)) {
                    Optional<String> place = asyncPlace(call.site(), holder, search.delegated);
                    Optional<SourceFile> file =
                            call.site().findCompilationUnit().map(search.files()::get);
                    if (place.isPresent()
                            && file.isPresent()
                            && search.reported().add(call.site())) {
                        search.violations()
                                .add(violation(
                                        file.get(),
                                        call.site(),
                                        message(
                                                holder,
                                                place.get(),
                                                " (через вызов '" + call.site().getNameAsString() + "(...)')")));
                    } else if (place.isEmpty() && visited.add(call.caller())) {
                        next.add(call.caller());
                    }
                }
            }
            frontier = next;
        }
    }

    private String message(String holder, String place, String path) {
        boolean scheduled = place.startsWith("задаче по расписанию");
        return holder + " читается в " + place + path + ": контекст хранится в ThreadLocal потока, который"
                + " обрабатывает запрос, а этот код выполняется в другом потоке - "
                + (SECURITY_HOLDER.equals(holder)
                        ? "getAuthentication() вернет null, и пользователь окажется неизвестен"
                        : "атрибутов запроса там нет: getRequestAttributes() вернет null, а currentRequestAttributes()"
                                + " бросит IllegalStateException")
                + (scheduled ? "; у задачи по расписанию запроса и пользователя нет вовсе - задайте их явно" : ADVICE);
    }

    // Задача сама задает контекст: SecurityContextHolder.getContext().setAuthentication(systemUser)
    private boolean isContextSetUp(MethodCallExpr read) {
        LambdaExpr lane = read.findAncestor(LambdaExpr.class).orElse(null);
        boolean request = read.getScope()
                .map(Object::toString)
                .filter(REQUEST_HOLDER::equals)
                .isPresent();
        return Nodes.enclosingCallable(read).stream()
                .flatMap(callable -> callable.findAll(MethodCallExpr.class).stream())
                .filter(call -> CONTEXT_SETTERS.contains(call.getNameAsString()))
                .filter(call -> request == call.getNameAsString().equals("setRequestAttributes"))
                .filter(call -> call.findAncestor(LambdaExpr.class).orElse(null) == lane)
                .anyMatch(call -> Nodes.isInside(read, call)
                        || call.getEnd().isPresent()
                                && read.getBegin().isPresent()
                                && call.getEnd().get().isBefore(read.getBegin().get())
                                && call.findAncestor(com.github.javaparser.ast.stmt.BlockStmt.class)
                                        .filter(block -> Nodes.isInside(read, block))
                                        .isPresent());
    }

    private boolean isHolderRead(MethodCallExpr call) {
        return HOLDER_READS.contains(call.getNameAsString())
                && call.getScope()
                        .filter(scope ->
                                SECURITY_HOLDER.equals(scope.toString()) || REQUEST_HOLDER.equals(scope.toString()))
                        .isPresent();
    }

    /**
     * @return описание места, если код в нем выполняется не в потоке запроса
     */
    private Optional<String> asyncPlace(Node node, String holder, Set<String> names) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && !(current instanceof MethodDeclaration)) {
            if (current instanceof LambdaExpr lambda) {
                Optional<String> start = asyncStart(lambda);
                if (start.isPresent()) {
                    return SECURITY_HOLDER.equals(holder) && delegated(lambda, names) ? Optional.empty() : start;
                }
            }
            current = current.getParentNode().orElse(null);
        }
        if (!(current instanceof MethodDeclaration method)) {
            return Optional.empty();
        }
        if (TransactionScopes.isAsync(method)) {
            Optional<AnnotationExpr> annotation = Annotations.findEffective(method, Set.of(ASYNC))
                    .or(() -> method.findAncestor(ClassOrInterfaceDeclaration.class)
                            .flatMap(t -> Annotations.find(t, ASYNC)));
            List<Expression> executor = annotation
                    .map(a -> AnnotationValues.expressions(a, Set.of("value")))
                    .orElse(List.of());
            String name = executor.isEmpty()
                    ? "taskExecutor"
                    : executor.getFirst().isStringLiteralExpr()
                            ? executor.getFirst().asStringLiteralExpr().asString()
                            : "";
            if (SECURITY_HOLDER.equals(holder) && names.contains(name)) {
                return Optional.empty();
            }
            return Optional.of("@Async-методе '" + method.getNameAsString() + "'");
        }
        return Annotations.has(method, SCHEDULED)
                ? Optional.of("задаче по расписанию '" + method.getNameAsString() + "'")
                : Optional.empty();
    }

    // executor.submit(() -> ...), CompletableFuture.runAsync(() -> ...), new Thread(() -> ...), parallelStream().map(x
    // -> ...)
    private Optional<String> asyncStart(LambdaExpr lambda) {
        Node owner = lambda.getParentNode().orElse(null);
        if (owner instanceof ObjectCreationExpr creation
                && THREAD.equals(creation.getType().getNameAsString())) {
            return Optional.of("новом потоке (new Thread)");
        }
        if (!(owner instanceof MethodCallExpr call)) {
            return Optional.empty();
        }
        if (ASYNC_STARTS.contains(call.getNameAsString())) {
            return Optional.of("задаче, переданной в '" + call.getNameAsString() + "(...)'");
        }
        boolean parallel = StreamChains.callsBefore(call).stream()
                .anyMatch(step -> PARALLEL.contains(step.getNameAsString())
                        && step.getArguments().isEmpty());
        return parallel ? Optional.of("параллельном стриме") : Optional.empty();
    }
}
