package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Set;

/** SLF4J проверяет фактический тип последнего аргумента, включая ссылки с типом Object. */
public final class LogThrowable {
    private static final Set<String> ERASED = Set.of("Object", "Serializable", "Comparable");
    private static final Set<String> THROWABLE = Set.of("Throwable");
    private static final int MAX_DEPTH = 10;

    private LogThrowable() {
    }

    public enum Role {
        VALUE, NULL, CAUSE, POSSIBLE_CAUSE
    }

    public static boolean runtime(Expression argument) {
        Role role = role(argument);
        return role == Role.CAUSE || role == Role.POSSIBLE_CAUSE;
    }

    public static Role role(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        LocalDefinitions definitions = null;
        for (int step = 0; step < MAX_DEPTH; step++) {
            if (value.isCastExpr()) {
                value = Nodes.unwrap(value.asCastExpr().getExpression());
                continue;
            }
            if (value.isNullLiteralExpr()) {
                return Role.NULL;
            }
            if (value.isLiteralExpr() || value.isArrayCreationExpr()) {
                return Role.VALUE;
            }
            if (value.isConditionalExpr()) {
                Expression branch = value;
                Boolean truth = ConstantValues.condition(branch.asConditionalExpr().getCondition()).orElse(null);
                if (truth != null) {
                    value = Nodes.unwrap(truth ? branch.asConditionalExpr().getThenExpr()
                            : branch.asConditionalExpr().getElseExpr());
                    continue;
                }
            }
            if (value instanceof MethodCallExpr call) {
                if (CauseOrigins.readsCause(call) && readsThrowable(call)) {
                    return switch (CauseOrigins.read(call)) {
                        case EMPTY -> Role.NULL;
                        case PRESENT -> Role.CAUSE;
                        case UNKNOWN -> Role.POSSIBLE_CAUSE;
                    };
                }
                if (call.getNameAsString().equals("orElse") || call.getNameAsString().equals("orElseGet")) {
                    FallbackSelection choice = FallbackSelection.of(call, new OptionalPresence()).orElse(null);
                    if (choice != null && choice.choices().size() == 1) {
                        value = choice.choices().getFirst();
                        continue;
                    }
                }
            }
            String type = LocalTypes.typeOf(value).orElse("");
            boolean throwable = declared(value, type);
            if ((throwable || ERASED.contains(type)) && value.isNameExpr()) {
                if (definitions == null) {
                    definitions = new LocalDefinitions(argument);
                }
                Expression source = definitions.source(value);
                if (source != value) {
                    value = source;
                    continue;
                }
            }
            return throwable ? Role.CAUSE : Role.VALUE;
        }
        return Role.VALUE;
    }

    public static boolean readsThrowable(MethodCallExpr method) {
        Expression scope = method.getScope().orElseThrow();
        return declared(scope, LocalTypes.typeOf(scope).orElse(""))
                || declared(method, LocalTypes.typeOf(method).orElse(""));
    }

    public static boolean dedicated(Expression input) {
        Expression value = Nodes.unwrap(input);
        return declared(value, LocalTypes.typeOf(value).orElse(""))
                || CauseOrigins.readsCause(value) && readsThrowable(value.asMethodCallExpr());
    }

    public static boolean declared(Expression value, String type) {
        if (type.isEmpty() || type.endsWith("[]") || !Character.isUpperCase(type.charAt(0))
                || type.equals("String") || ERASED.contains(type)) {
            return false;
        }
        if (ProjectDeclarations.of(value).find(type, value).isPresent()) {
            return ExceptionHierarchy.of(value, type).contains("Throwable")
                    || Types.isKindOf(value, THROWABLE).orElse(false);
        }
        return LogBindings.throwable(type) || type.endsWith("Error") && Types.isKindOf(value, THROWABLE).orElse(false);
    }
}
