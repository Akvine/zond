package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Контракты методов с мутациями. Для методов проекта сначала проверяется тело. */
public final class PeekMethods {
    private static final Set<String> MUTATING = Set.of(
            "add", "addAll", "addFirst", "addLast", "addIfAbsent", "addAllAbsent",
            "put", "putAll", "putIfAbsent", "putFirst", "putLast", "remove", "removeAll", "removeFirst",
            "removeLast", "retainAll", "removeIf", "clear", "push", "pop", "offer", "offerFirst", "offerLast",
            "poll", "pollFirst", "pollLast", "sort", "replace", "replaceAll", "merge", "compute",
            "computeIfAbsent", "computeIfPresent", "set", "append", "insert", "delete", "deleteCharAt",
            "increment", "decrement", "incrementAndGet", "getAndIncrement", "decrementAndGet", "getAndDecrement",
            "addAndGet", "getAndAdd", "getAndSet", "compareAndSet", "compareAndExchange", "updateAndGet",
            "getAndUpdate", "accumulateAndGet", "getAndAccumulate", "accumulate", "lazySet", "reset");
    private static final Set<String> IMMUTABLE = Set.of("BigInteger", "BigDecimal", "String", "Instant",
            "LocalDate", "LocalDateTime", "Duration", "Period", "ZonedDateTime", "OffsetDateTime");
    private static final Set<String> ARRAYS = Set.of("fill", "sort", "parallelSort", "parallelPrefix",
            "setAll", "parallelSetAll");
    private static final Set<String> COLLECTIONS = Set.of("addAll", "sort", "copy", "fill", "shuffle", "swap",
            "rotate", "reverse", "replaceAll");
    private static final Set<String> REPOSITORY_WRITES = Set.of("save", "saveAll", "saveAndFlush", "saveAllAndFlush",
            "delete", "deleteById", "deleteAll", "deleteAllInBatch", "deleteAllById", "flush");
    private static final Set<String> DATABASE_WRITES = Set.of("persist", "merge", "remove", "flush", "detach", "clear");
    private static final Set<String> REPOSITORIES = Set.of("Repository", "CrudRepository", "ListCrudRepository",
            "JpaRepository", "MongoRepository", "PagingAndSortingRepository");

    private PeekMethods() {
    }

    public static boolean writes(String method, String type) {
        if (IMMUTABLE.contains(type)) {
            return false;
        }
        if (REPOSITORY_WRITES.contains(method) && (REPOSITORIES.contains(type) || type.endsWith("Repository"))
                || DATABASE_WRITES.contains(method) && type.equals("EntityManager")
                || method.equals("publishEvent") && type.equals("ApplicationEventPublisher")
                || method.equals("update") && type.endsWith("JdbcTemplate")) {
            return true;
        }
        return MUTATING.contains(method) || method.startsWith("set") && method.length() > 3
                && Character.isUpperCase(method.charAt(3));
    }

    public static String receiverType(Expression expression) {
        if (expression == null) {
            return "";
        }
        Expression current = Nodes.unwrap(expression);
        if (current.isStringLiteralExpr() || current.isTextBlockLiteralExpr()) {
            return "String";
        }
        if (current.isFieldAccessExpr()) {
            if (LibrarySymbols.constantOwner(current, "java.math.BigInteger")) {
                return "BigInteger";
            }
            if (LibrarySymbols.constantOwner(current, "java.math.BigDecimal")) {
                return "BigDecimal";
            }
        }
        return LocalTypes.typeOf(current).orElse("");
    }

    public static Expression destination(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getArguments().size() == 5 && name.equals("arraycopy") && LibrarySymbols.on(call, "java.lang.System")) {
            return call.getArgument(2);
        }
        if (!call.getArguments().isEmpty() && (ARRAYS.contains(name) && LibrarySymbols.on(call, "java.util.Arrays")
                || COLLECTIONS.contains(name) && LibrarySymbols.on(call, "java.util.Collections"))) {
            return call.getArgument(0);
        }
        return null;
    }
}
