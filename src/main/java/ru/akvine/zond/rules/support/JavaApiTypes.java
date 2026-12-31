package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;
import java.util.Set;

/**
 * Резервные сигнатуры JDK для файлов без полного classpath. Сначала проверяем владельца,
 * затем форму вызова. У перегрузок Math учитываем распаковку и числовое расширение.
 */
public final class JavaApiTypes {
    private static final Set<String> MATH_UNARY = Set.of(
            "sqrt", "cbrt", "exp", "expm1", "log", "log10", "log1p", "sin", "cos", "tan",
            "acos", "asin", "atan", "sinh", "cosh", "tanh", "toDegrees", "toRadians", "rint", "ceil", "floor");
    private static final Set<String> MATH_BINARY = Set.of("hypot", "pow", "atan2", "IEEEremainder");
    private static final Set<String> COLLECTIONS = Set.of(
            "Collection", "List", "Set", "Map", "Queue", "Deque", "ArrayList", "LinkedList", "HashSet",
            "HashMap", "LinkedHashSet", "LinkedHashMap", "TreeMap", "TreeSet", "ArrayDeque", "ConcurrentHashMap");
    private static final Set<String> TEXT_CONVERSIONS = Set.of("Integer", "Long", "Byte", "Short", "Character",
            "Double", "Float", "Boolean");
    private static final Set<String> CHAR_SEQUENCES = Set.of("String", "StringBuilder", "StringBuffer", "CharSequence");
    private static final Set<String> STREAMS = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");

    private JavaApiTypes() {
    }

    public static Optional<String> resultType(MethodCallExpr call) {
        String name = call.getNameAsString();
        int arity = call.getArguments().size();
        if (arity == 0) {
            return switch (name) {
                case "length" -> receiver(call, CHAR_SEQUENCES, "int");
                case "size" -> receiver(call, COLLECTIONS, "int");
                case "count" -> receiver(call, STREAMS, "long");
                case "nextToken" -> tokenizerResult(call, "String");
                case "countTokens" -> tokenizerResult(call, "int");
                case "hasMoreTokens" -> tokenizerResult(call, "boolean");
                case "trim", "strip", "stripLeading", "stripTrailing", "toUpperCase", "toLowerCase" ->
                        receiver(call, Set.of("String"), "String");
                default -> Optional.empty();
            };
        }
        if (textConversion(call, name, arity)) {
            return Optional.of("String");
        }
        if (arity == 1 && name.equals("charAt")) {
            return receiver(call, CHAR_SEQUENCES, "char");
        }
        if (arity == 1 && (name.equals("codePointAt") || name.equals("codePointBefore"))) {
            return receiver(call, Set.of("String", "StringBuilder", "StringBuffer"), "int");
        }
        if (name.equals("nextToken") && arity == 1 && isString(call.getArgument(0))) {
            return tokenizerResult(call, "String");
        }
        if (arity == 1 && (MATH_UNARY.contains(name) || name.equals("round") || name.equals("abs"))
                && isMath(call)) {
            return NumericTypes.promoted(call.getArgument(0)).map(argument -> switch (name) {
                case "round" -> argument.equals("double") ? "long" : "int";
                case "abs" -> argument;
                default -> "double";
            });
        }
        if (arity == 2 && (MATH_BINARY.contains(name) || name.equals("max") || name.equals("min"))
                && isMath(call)) {
            return NumericTypes.promoted(call.getArgument(0), call.getArgument(1))
                    .map(type -> MATH_BINARY.contains(name) ? "double" : type);
        }
        return Optional.empty();
    }

    public static boolean textConversion(MethodCallExpr call, String name, int arity) {
        if (name.equals("valueOf") || name.equals("copyValueOf")) {
            return (arity == 1 || arity == 3) && staticOwner(call, "java.lang.String");
        }
        if (arity != 1 && arity != 2) {
            return false;
        }
        return switch (name) {
            case "toString" -> staticOwner(call, "java.util.Objects")
                    || arity == 1 && TEXT_CONVERSIONS.stream().anyMatch(type -> staticOwner(call, "java.lang." + type))
                    || arity == 2 && (staticOwner(call, "java.lang.Integer") || staticOwner(call, "java.lang.Long"));
            case "toUnsignedString" -> staticOwner(call, "java.lang.Integer") || staticOwner(call, "java.lang.Long");
            case "toHexString" -> arity == 1 && (staticOwner(call, "java.lang.Integer") || staticOwner(call, "java.lang.Long")
                    || staticOwner(call, "java.lang.Float") || staticOwner(call, "java.lang.Double"));
            case "toBinaryString", "toOctalString" -> arity == 1
                    && (staticOwner(call, "java.lang.Integer") || staticOwner(call, "java.lang.Long"));
            default -> false;
        };
    }

    public static Optional<String> receiver(MethodCallExpr call, Set<String> owners, String result) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || !LibraryTypes.matches(scope, owners)) {
            return Optional.empty();
        }
        ClassOrInterfaceType declared = LibraryTypes.declared(scope).flatMap(type -> type.toClassOrInterfaceType())
                .orElse(null);
        if (declared != null) {
            if (declared.getScope().isPresent()) {
                return declared.getNameWithScope().startsWith("java.") ? Optional.of(result) : Optional.empty();
            }
            String name = declared.getNameAsString();
            if (ProjectDeclarations.of(scope).find(name, scope).isPresent()
                    || LibraryTypes.parameter(scope, name).isPresent()) {
                return Optional.empty();
            }
        }
        return Optional.of(result);
    }

    public static Optional<String> tokenizerResult(MethodCallExpr call, String result) {
        return call.getScope().filter(scope -> LibraryTypes.isType(scope, "java.util.StringTokenizer"))
                .map(scope -> result);
    }

    public static boolean isString(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        return value.isStringLiteralExpr() || value.isTextBlockLiteralExpr() || LibraryTypes.isType(value, "java.lang.String");
    }

    public static boolean isMath(MethodCallExpr call) {
        return staticOwner(call, "java.lang.Math") || staticOwner(call, "java.lang.StrictMath");
    }

    public static boolean requiresDoubleArguments(MethodCallExpr call) {
        int arity = call.getArguments().size();
        return (arity == 1 && MATH_UNARY.contains(call.getNameAsString())
                || arity == 2 && MATH_BINARY.contains(call.getNameAsString())) && isMath(call);
    }

    public static boolean staticOwner(MethodCallExpr call, String owner) {
        if (call.getScope().isPresent()) {
            Expression scope = call.getScope().get();
            String simpleName = owner.substring(owner.lastIndexOf('.') + 1);
            return MethodCalls.isStaticCallOn(call, owner)
                    && (scope.isFieldAccessExpr() || LibraryTypes.imported(scope, owner, simpleName));
        }
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        if (unit == null || Types.isDeclaredInProject(call)) {
            return false;
        }
        String method = call.getNameAsString();
        boolean imported = false;
        for (ImportDeclaration item : unit.getImports()) {
            if (!item.isStatic()) {
                continue;
            }
            String name = item.getNameAsString();
            if (item.isAsterisk() || name.endsWith("." + method)) {
                if (!name.equals(item.isAsterisk() ? owner : owner + "." + method)) {
                    return false;
                }
                imported = true;
            }
        }
        return imported && unit.findFirst(MethodDeclaration.class, local -> local.getNameAsString().equals(method)).isEmpty();
    }
}
