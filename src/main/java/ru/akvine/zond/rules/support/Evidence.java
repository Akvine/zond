package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/** Небольшие предикаты для проверок с несколькими связанными операциями. */
public final class Evidence {
    private Evidence() {
    }

    private static final Set<String> QUERIES = Set.of("Query", "TypedQuery", "PreparedStatement");
    private static final Pattern EXECUTOR =
            Pattern.compile(".*(Executor|ExecutorService|ExecutorPool|ThreadPool|ForkJoinPool|CompletionService)");

    public static String receiver(MethodCallExpr call) {
        return call.getScope().map(Evidence::ref).orElse("");
    }

    public static String ref(Expression value) {
        Expression expr = Nodes.unwrap(value);
        return expr.isFieldAccessExpr() && expr.asFieldAccessExpr().getScope().isThisExpr()
                ? expr.asFieldAccessExpr().getNameAsString()
                : expr.toString();
    }

    public static String receiverType(MethodCallExpr call) {
        return call.getScope().flatMap(LocalTypes::typeOf).orElse("");
    }

    public static boolean same(Expression a, Expression b) {
        if (!ref(a).equals(ref(b))) {
            return false;
        }
        Optional<Node> first = LocalTypes.findDeclaration(a);
        Optional<Node> second = LocalTypes.findDeclaration(b);
        return first.orElse(null) == second.orElse(null);
    }

    public static boolean sameReceiver(MethodCallExpr first, MethodCallExpr other) {
        return first.getScope().isPresent()
                && other.getScope().isPresent()
                && same(first.getScope().get(), other.getScope().get());
    }

    public static boolean uses(Node node, String name) {
        return node.findFirst(NameExpr.class, n -> name.equals(n.getNameAsString()))
                .isPresent();
    }

    public static boolean named(MethodCallExpr call, String... names) {
        return Arrays.asList(names).contains(call.getNameAsString());
    }

    public static Optional<MethodDeclaration> method(Node node) {
        return node.findAncestor(MethodDeclaration.class);
    }

    public static Stream<MethodCallExpr> inside(Node root) {
        return root.findAll(MethodCallExpr.class).stream()
                .filter(c -> !(root instanceof MethodDeclaration) || method(c).orElse(null) == root);
    }

    public static boolean before(Node a, Node b) {
        return a.getEnd().flatMap(end -> b.getBegin().map(end::isBefore)).orElse(false) && !Branches.areExclusive(a, b);
    }

    public static boolean between(Node first, Node middle, Node last) {
        return before(first, middle) && before(middle, last);
    }

    public static Optional<VariableDeclarator> assigned(Expression e) {
        return e.findAncestor(VariableDeclarator.class)
                .filter(v -> v.getInitializer().map(Nodes::unwrap).orElse(null) == e);
    }

    public static boolean discarded(MethodCallExpr call) {
        if (!(call.getParentNode().orElse(null) instanceof ExpressionStmt stmt)) {
            return false;
        }
        if (stmt.getParentNode().orElse(null) instanceof LambdaExpr lambda) {
            return lambda.getParentNode().orElse(null) instanceof MethodCallExpr parent
                    && named(parent, "forEach", "ifPresent", "doOnNext", "doOnSuccess", "doOnError", "peek");
        }
        return !(stmt.getParentNode().orElse(null) instanceof SwitchEntry);
    }

    public static String member(AnnotationExpr a, String key) {
        if ("value".equals(key) && a.isSingleMemberAnnotationExpr()) {
            return literal(a.asSingleMemberAnnotationExpr().getMemberValue());
        }
        return Queries.member(a, key).map(Evidence::literal).orElse("");
    }

    public static String annotation(NodeWithAnnotations<?> n, String annotation, String key) {
        return Annotations.find(n, annotation).map(a -> member(a, key)).orElse("");
    }

    public static String literal(Expression expression) {
        if (expression.isStringLiteralExpr()) {
            return expression.asStringLiteralExpr().asString();
        }
        if (expression.isTextBlockLiteralExpr()) {
            return expression.asTextBlockLiteralExpr().asString();
        }
        return expression.toString();
    }

    public static long positive(String raw) {
        try {
            long n = Long.parseLong(raw.trim().replace("_", "").replaceFirst("[Ll]$", ""));
            return n > 0 ? n : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static final Pattern DURATION = Pattern.compile("(?i)(\\d+)(ms|s|m|h|d)?");

    /** Значения без единицы считаются миллисекундами. Неизвестную величину нельзя считать нулём. */
    public static long millis(String raw) {
        Matcher m = DURATION.matcher(raw.trim());
        try {
            if (!m.matches()) {
                return Duration.parse(raw).toMillis();
            }
            long amount = Long.parseLong(m.group(1));
            return Math.multiplyExact(
                    amount,
                    switch (Objects.toString(m.group(2), "ms").toLowerCase(Locale.ROOT)) {
                        case "s" -> 1000L;
                        case "m" -> 60_000L;
                        case "h" -> 3_600_000L;
                        case "d" -> 86_400_000L;
                        default -> 1L;
                    });
        } catch (IllegalArgumentException | ArithmeticException | java.time.DateTimeException ignored) {
            return -1;
        }
    }

    public static boolean writes(MethodCallExpr c) {
        return named(c, "save", "saveAll", "saveAndFlush", "delete", "deleteById", "deleteAll")
                        && (Repositories.isRepositoryCall(c)
                                || c.getScope()
                                        .filter(scope -> LocalTypes.findDeclaration(scope)
                                                        .flatMap(LocalTypes::declaredType)
                                                        .filter(Repositories::isRepository)
                                                        .isPresent()
                                                && Types.projectType(scope).isEmpty())
                                        .isPresent())
                || named(c, "persist", "merge", "remove") && entityManager(c)
                || named(c, "update", "batchUpdate") && receiverType(c).endsWith("JdbcTemplate")
                || named(c, "executeUpdate") && QUERIES.contains(receiverType(c));
    }

    public static boolean entityManager(MethodCallExpr c) {
        return "EntityManager".equals(receiverType(c));
    }

    public static boolean asyncCall(MethodCallExpr c) {
        return CodeContexts.isExecutorCall(c)
                        && (!named(c, "submit")
                                || receiverType(c).isBlank()
                                || EXECUTOR.matcher(receiverType(c)).matches())
                || named(c, "runAsync", "supplyAsync")
                        && (receiver(c).endsWith("CompletableFuture")
                                || c.getScope().isEmpty());
    }

    public static boolean waited(MethodCallExpr task, MethodCallExpr next) {
        if (task.findAncestor(
                        MethodCallExpr.class,
                        c -> named(c, "join", "get") && c.getScope().orElse(null) == task && before(c, next))
                .isPresent()) {
            return true;
        }
        return assigned(task)
                .filter(v -> method(next).stream()
                        .flatMap(Evidence::inside)
                        .anyMatch(c -> named(c, "get", "join")
                                && between(task, c, next)
                                && !CodeContexts.isDeferred(c)
                                && c.findAncestor(IfStmt.class)
                                        .map(b -> Nodes.isInside(next, b))
                                        .orElse(true)
                                && c.getScope()
                                                .flatMap(LocalTypes::findDeclaration)
                                                .orElse(null)
                                        == v))
                .isPresent();
    }

    public static boolean longRunning(MethodCallExpr call) {
        return writes(call)
                || HttpCalls.describeKnownClient(call).isPresent()
                || Messaging.describeSend(call).isPresent();
    }

    public static Optional<MethodDeclaration> target(Review scan, MethodCallExpr site) {
        List<MethodDeclaration> targets = scan.graph().targetsOf(site);
        return targets.size() == 1 ? Optional.of(targets.getFirst()) : Optional.empty();
    }
}
