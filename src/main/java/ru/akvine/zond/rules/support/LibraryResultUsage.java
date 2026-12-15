package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;

import java.util.Set;

public final class LibraryResultUsage {
    private static final Set<String> COLLECTIONS = Set.of(
            "Collection", "List", "Set", "ArrayList", "LinkedList", "Vector", "TreeSet", "HashSet",
            "LinkedHashSet", "ImmutableCollection", "ImmutableList", "ImmutableSet", "SortedSet", "NavigableSet",
            "CopyOnWriteArrayList", "Queue", "Deque", "ArrayDeque");
    private static final Set<String> MAPS = Set.of(
            "Map", "HashMap", "ConcurrentHashMap", "TreeMap", "SortedMap", "ConcurrentMap", "NavigableMap",
            "EnumMap", "LinkedHashMap", "ImmutableMap");
    private static final Set<String> TEXT = Set.of("CharSequence", "StringBuffer", "StringBuilder");
    private static final Set<String> WRAPPERS = Set.of(
            "Byte", "Short", "Integer", "Long", "Float", "Double", "Number");
    private static final Set<String> BIT_OPERATIONS = Set.of("reverse", "reverseBytes", "bitCount",
            "highestOneBit", "lowestOneBit", "numberOfLeadingZeros", "numberOfTrailingZeros",
            "signum", "rotateLeft", "rotateRight", "toBinaryString", "toHexString", "toOctalString");
    private static final Set<String> TIME_CONVERSIONS = Set.of(
            "toNanos", "toMicros", "toMillis", "toSeconds", "toMinutes", "toHours", "toDays", "convert");
    private static final Set<String> TIME_UNITS = Set.of(
            "NANOSECONDS", "MICROSECONDS", "MILLISECONDS", "SECONDS", "MINUTES", "HOURS", "DAYS");
    private static final Set<String> EXCEPTIONS = Set.of(
            "Throwable", "Exception", "RuntimeException", "Error", "IOException", "SQLException");
    private static final Set<String> OPTIONALS = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");

    private LibraryResultUsage() {
    }

    public static boolean discardedQuery(MethodCallExpr call) {
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        int count = call.getArguments().size();
        String name = call.getNameAsString();
        if (BIT_OPERATIONS.contains(name)) {
            return MethodCalls.isStaticCallOn(call, "java.lang.Integer")
                    || MethodCalls.isStaticCallOn(call, "java.lang.Long");
        }
        if (TIME_CONVERSIONS.contains(name) && count > 0) {
            return isTimeUnit(receiver);
        }
        return switch (name) {
            case "size", "isEmpty" -> count == 0 && (LibraryTypes.matches(receiver, COLLECTIONS)
                    || LibraryTypes.matches(receiver, MAPS) || LibraryTypes.matches(receiver, OPTIONALS));
            case "contains" -> count == 1 && LibraryTypes.matches(receiver, COLLECTIONS);
            case "keySet", "entrySet", "values" -> count == 0 && LibraryTypes.matches(receiver, MAPS);
            case "containsKey", "containsValue" -> count == 1 && LibraryTypes.matches(receiver, MAPS);
            case "getKey", "getValue" -> count == 0 && isMapEntry(receiver);
            case "toArray" -> LibraryTypes.matches(receiver, COLLECTIONS) && freshArray(call);
            case "isPresent" -> count == 0 && LibraryTypes.matches(receiver, OPTIONALS);
            case "map", "filter" -> count == 1 && LibraryTypes.isType(receiver, "java.util.Optional")
                    && simpleTransformation(call.getArgument(0));
            case "or" -> count == 1 && LibraryTypes.matches(receiver, Set.of("Optional"))
                    && returnsEmptyOptional(call.getArgument(0));
            case "count" -> count == 0 && isCharacterStream(receiver);
            case "toFormatter" -> LibraryTypes.matches(receiver, Set.of("DateTimeFormatterBuilder"));
            case "byteValue", "shortValue", "intValue", "longValue", "doubleValue", "floatValue" ->
                    count == 0 && LibraryTypes.matches(receiver, WRAPPERS);
            case "charAt", "chars", "codePoints", "length", "subSequence" -> LibraryTypes.matches(receiver, TEXT);
            case "getDeclaringClass", "name", "ordinal" -> count == 0
                    && LibraryTypes.matches(receiver, Set.of("Enum", "TimeUnit"));
            case "getCause", "getLocalizedMessage", "getMessage", "getStackTrace", "getSuppressed" ->
                    count == 0 && LibraryTypes.matches(receiver, EXCEPTIONS);
            case "desiredAssertionStatus" -> count == 0 && LibraryTypes.matches(receiver, Set.of("Class"));
            case "equals" -> count == 1 && !call.getArgument(0).isNullLiteralExpr()
                    && !Types.isDeclaredInProject(call);
            case "hashCode", "toString" -> count == 0 && !Types.isDeclaredInProject(call);
            default -> false;
        };
    }

    public static boolean nonVoidFunction(MethodCallExpr call) {
        if (!call.getNameAsString().equals("apply") || call.getScope().isEmpty()) {
            return false;
        }
        // В finally обработчик завершения вызывают ради уведомления или освобождения ресурсов.
        if (call.findAncestor(TryStmt.class).flatMap(TryStmt::getFinallyBlock)
                .filter(block -> block.isAncestorOf(call)).isPresent()) {
            return false;
        }
        Expression scope = call.getScope().get();
        int count = call.getArguments().size();
        if (count != 1 && count != 2
                || !LibraryTypes.matches(scope, count == 1 ? Set.of("Function") : Set.of("BiFunction"))) {
            return false;
        }
        return LibraryTypes.declared(scope).flatMap(type -> LibraryTypes.argument(type, count))
                .filter(Type::isClassOrInterfaceType)
                .filter(type -> !LocalTypes.typeName(type).equals("Void"))
                .filter(type -> LibraryTypes.parameter(scope, LocalTypes.typeName(type)).isEmpty()).isPresent();
    }

    public static boolean freshArray(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return true;
        }
        if (call.getArguments().size() != 1) {
            return false;
        }
        Expression destination = Nodes.unwrap(call.getArgument(0));
        return destination.isArrayCreationExpr() || destination.isMethodReferenceExpr()
                && destination.asMethodReferenceExpr().getIdentifier().equals("new")
                && destination.asMethodReferenceExpr().getScope().isTypeExpr()
                && destination.asMethodReferenceExpr().getScope().asTypeExpr().getType().isArrayType();
    }

    // map может вызываться ради сохранения или валидации. Не считаем произвольный callback чистым.
    public static boolean simpleTransformation(Expression argument) {
        if (!(Nodes.unwrap(argument) instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return false;
        }
        Expression body = lambda.getExpressionBody().orElse(null);
        if (body == null && lambda.getBody().isBlockStmt()
                && lambda.getBody().asBlockStmt().getStatements().size() == 1
                && lambda.getBody().asBlockStmt().getStatement(0) instanceof ReturnStmt result) {
            body = result.getExpression().orElse(null);
        }
        return body != null && pureExpression(body, lambda.getParameter(0).getNameAsString());
    }

    public static boolean pureExpression(Expression expression, String parameter) {
        Expression value = Nodes.unwrap(expression);
        if (value.isNameExpr()) {
            return parameter.equals(value.asNameExpr().getNameAsString());
        }
        if (value instanceof BinaryExpr binary) {
            // Деление на переданное число может использоваться для проверки с исключением.
            if (binary.getOperator() == BinaryExpr.Operator.DIVIDE
                    || binary.getOperator() == BinaryExpr.Operator.REMAINDER) {
                return false;
            }
            return pureExpression(binary.getLeft(), parameter) && pureExpression(binary.getRight(), parameter);
        }
        if (value instanceof UnaryExpr unary) {
            return switch (unary.getOperator()) {
                case MINUS, PLUS, LOGICAL_COMPLEMENT, BITWISE_COMPLEMENT ->
                        pureExpression(unary.getExpression(), parameter);
                default -> false;
            };
        }
        if (value.isConditionalExpr()) {
            return pureExpression(value.asConditionalExpr().getCondition(), parameter)
                    && pureExpression(value.asConditionalExpr().getThenExpr(), parameter)
                    && pureExpression(value.asConditionalExpr().getElseExpr(), parameter);
        }
        return value.isLiteralExpr();
    }

    public static boolean returnsEmptyOptional(Expression expression) {
        if (!expression.isLambdaExpr()) {
            return false;
        }
        return expression.asLambdaExpr().getExpressionBody().map(Nodes::unwrap)
                .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                .filter(call -> MethodCalls.isCallOn(call, "Optional", "empty")).isPresent();
    }

    public static boolean isCharacterStream(Expression receiver) {
        return receiver instanceof MethodCallExpr call && call.getArguments().isEmpty()
                && (call.getNameAsString().equals("chars") || call.getNameAsString().equals("codePoints"))
                && call.getScope().filter(scope -> LibraryTypes.matches(scope, TEXT)
                || LibraryTypes.matches(scope, Set.of("String"))).isPresent();
    }

    public static boolean isTimeUnit(Expression expression) {
        if (LibraryTypes.matches(expression, Set.of("TimeUnit"))) {
            return true;
        }
        if (expression.isFieldAccessExpr()) {
            return TIME_UNITS.contains(expression.asFieldAccessExpr().getNameAsString())
                    && MethodCalls.isType(expression.asFieldAccessExpr().getScope(), "TimeUnit");
        }
        if (!expression.isNameExpr() || !TIME_UNITS.contains(expression.asNameExpr().getNameAsString())
                || LocalTypes.findDeclaration(expression).isPresent()) {
            return false;
        }
        return expression.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> item.isStatic() && (item.isAsterisk()
                        ? item.getNameAsString().equals("java.util.concurrent.TimeUnit")
                        : item.getNameAsString().equals("java.util.concurrent.TimeUnit." + expression)));
    }

    public static boolean isMapEntry(Expression receiver) {
        return LibraryTypes.matches(receiver, Set.of("Entry")) && LibraryTypes.declared(receiver)
                .filter(type -> type.asString().contains("Map.Entry")
                        || receiver.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                        .anyMatch(item -> item.getNameAsString().equals("java.util.Map.Entry"))).isPresent();
    }
}
