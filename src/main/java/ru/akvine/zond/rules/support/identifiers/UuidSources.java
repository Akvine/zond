package ru.akvine.zond.rules.support.identifiers;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.Set;
import java.util.UUID;

/** Восстанавливает происхождение UUID по константам, локальным ссылкам и однозначным фабричным методам. */
public final class UuidSources {
    public static final String JDK = "java.util.UUID";
    private static final String CREATOR = "com.github.f4b6a3.uuid.UuidCreator";
    private static final String GENERATORS = "com.fasterxml.uuid.Generators";
    private static final Set<String> FACTORIES = Set.of("randomUUID", "nameUUIDFromBytes", "ofEpochMillis", "fromString");
    private static final int MAX_DEPTH = 10;
    private int remaining = 40;

    private UuidSources() {
    }

    public static UuidOrigin resolve(Expression expression) {
        return new UuidSources().resolve(expression, 0);
    }

    private UuidOrigin resolve(Expression expression, int depth) {
        if (depth > MAX_DEPTH || --remaining < 0) {
            return UuidOrigin.OTHER;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ConditionalExpr choice) {
            Boolean result = ConstantValues.condition(choice.getCondition()).orElse(null);
            if (result != null) {
                return resolve(result ? choice.getThenExpr() : choice.getElseExpr(), depth + 1);
            }
            return resolve(choice.getThenExpr(), depth + 1).merge(resolve(choice.getElseExpr(), depth + 1));
        }
        if (value instanceof NameExpr || value instanceof FieldAccessExpr) {
            Expression initial = initial(value);
            if (initial != null) {
                UuidOrigin origin = resolve(initial, depth + 1);
                if (origin.identifier()) {
                    return origin;
                }
            }
        }
        if (value instanceof ObjectCreationExpr creation && creation.getArguments().size() == 2
                && LibraryTypes.isType(creation.getType(), JDK)) {
            Long high = integer(creation.getArgument(0));
            Long low = integer(creation.getArgument(1));
            return new UuidOrigin(true, high == null ? -1 : new UUID(high, 0).version(),
                    low == null ? -1 : new UUID(0, low).variant());
        }
        if (value instanceof MethodCallExpr call) {
            UuidOrigin origin = factory(call, depth);
            if (origin.identifier()) {
                return origin;
            }
        }
        return LibraryTypes.isType(value, JDK) ? UuidOrigin.UNKNOWN : UuidOrigin.OTHER;
    }

    private UuidOrigin factory(MethodCallExpr call, int depth) {
        String name = call.getNameAsString();
        if (FACTORIES.contains(name) && JavaApiTypes.staticOwner(call, JDK)) {
            return switch (name) {
                case "randomUUID" -> UuidOrigin.standard(4);
                case "nameUUIDFromBytes" -> UuidOrigin.standard(3);
                case "ofEpochMillis" -> UuidOrigin.standard(7);
                default -> parse(call, depth);
            };
        }
        if (name.startsWith("get") && JavaApiTypes.staticOwner(call, CREATOR)) {
            return switch (name) {
                case "getTimeBased", "getTimeBasedWithHash", "getTimeBasedWithRandom", "getTimeBasedWithMac" ->
                        UuidOrigin.standard(1);
                case "getRandomBased", "getRandomBasedFast" -> UuidOrigin.standard(4);
                case "getTimeOrdered", "getTimeOrderedWithHash", "getTimeOrderedWithRandom", "getTimeOrderedWithMac" ->
                        UuidOrigin.standard(6);
                case "getTimeOrderedEpoch", "getTimeOrderedEpochPlus1", "getTimeOrderedEpochPlusN",
                        "getTimeOrderedEpochFast" -> UuidOrigin.standard(7);
                case "getNil" -> UuidOrigin.from(new UUID(0, 0));
                case "getMax" -> UuidOrigin.from(new UUID(-1, -1));
                default -> UuidOrigin.OTHER;
            };
        }
        if (name.equals("generate") && call.getScope().isPresent()) {
            Expression generator = dereference(call.getScope().get());
            if (generator instanceof MethodCallExpr method && JavaApiTypes.staticOwner(method, GENERATORS)) {
                return switch (method.getNameAsString()) {
                    case "timeBasedGenerator" -> UuidOrigin.standard(1);
                    case "randomBasedGenerator" -> UuidOrigin.standard(4);
                    case "timeBasedReorderedGenerator" -> UuidOrigin.standard(6);
                    case "timeBasedEpochGenerator", "timeBasedEpochRandomGenerator" -> UuidOrigin.standard(7);
                    default -> UuidOrigin.OTHER;
                };
            }
        }
        if (call.getArguments().isEmpty()) {
            Expression result = returned(call);
            if (result != null) {
                return resolve(result, depth + 1);
            }
        }
        return UuidOrigin.OTHER;
    }

    private UuidOrigin parse(MethodCallExpr call, int depth) {
        if (call.getArguments().size() != 1) {
            return UuidOrigin.UNKNOWN;
        }
        Expression argument = call.getArgument(0);
        String text = string(argument);
        if (text != null) {
            UUID id = parseLiteral(text);
            return id == null ? UuidOrigin.OTHER : UuidOrigin.from(id);
        }
        if (dereference(argument) instanceof MethodCallExpr format && format.getNameAsString().equals("toString")
                && format.getArguments().isEmpty() && format.getScope().isPresent()) {
            return resolve(format.getScope().get(), depth + 1);
        }
        return UuidOrigin.UNKNOWN;
    }

    public static UUID parseLiteral(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static Expression returned(MethodCallExpr call) {
        MethodDeclaration method = Types.declaration(call).orElse(null);
        if (method == null && (call.getScope().isEmpty() || call.getScope().get().isThisExpr())) {
            TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
            if (owner != null) {
                method = MethodCalls.findCallee(call, owner).orElse(null);
            }
        }
        if (method == null || !method.isPrivate() && !method.isStatic() && !method.isFinal()
                || !LibraryTypes.isType(method.getType(), JDK) || method.getBody().isEmpty()) {
            return null;
        }
        BlockStmt body = method.getBody().get();
        if (body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt result) {
            return result.getExpression().orElse(null);
        }
        return null;
    }

    public static Long integer(Expression expression) {
        Object value = ConstantValues.evaluate(expression).orElse(null);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        return null;
    }

    public static String string(Expression expression) {
        return ConstantValues.evaluate(expression).filter(String.class::isInstance)
                .map(String.class::cast).orElse(null);
    }

    public static Expression dereference(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        for (int i = 0; i < MAX_DEPTH && (value instanceof NameExpr || value instanceof FieldAccessExpr); i++) {
            Expression initial = initial(value);
            if (initial == null) {
                break;
            }
            value = Nodes.unwrap(initial);
        }
        return value;
    }

    private static Expression initial(Expression value) {
        return ConstantDeclarations.variable(value).filter(ConstantDeclarations::stable)
                .flatMap(VariableDeclarator::getInitializer).orElse(null);
    }
}
