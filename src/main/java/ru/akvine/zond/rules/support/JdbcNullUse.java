package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.Set;

/** Распаковка результата запроса непосредственно или через локальную переменную без перезаписи. */
public final class JdbcNullUse {
    private static final Set<String> PRIMITIVES = Set.of(
            "byte", "short", "int", "long", "double", "float", "boolean", "char");
    private static final Set<String> BOXED = Set.of(
            "Byte", "Short", "Integer", "Long", "Double", "Float", "Boolean", "Character");
    private static final Set<String> PRIMITIVE_GETTERS = Set.of(
            "getInt", "getLong", "getShort", "getByte", "getDouble", "getFloat", "getBoolean", "findColumn");
    private static final Set<String> ASSERTIONS = Set.of("requireNonNull", "checkNotNull", "notNull");
    private static final int MAX_ALIASES = 3;

    private final boolean canUnbox;

    private JdbcNullUse(String targetType) {
        canUnbox = PRIMITIVES.contains(targetType) || BOXED.contains(targetType);
    }

    public static boolean requiresValue(MethodCallExpr call, String targetType) {
        return !PRIMITIVE_GETTERS.contains(call.getNameAsString()) && new JdbcNullUse(targetType).unboxed(call, 0);
    }

    private boolean unboxed(Expression value, int depth) {
        Expression current = value;
        while (current.getParentNode().orElse(null) instanceof EnclosedExpr enclosed) {
            current = enclosed;
        }
        Node parent = current.getParentNode().orElse(null);
        if (parent instanceof ReturnStmt) {
            return primitiveReturn(parent);
        }
        if (parent instanceof AssignExpr assignment && assignment.getValue() == current) {
            return LocalTypes.findDeclaration(assignment.getTarget()).flatMap(LocalTypes::declaredType)
                    .filter(PRIMITIVES::contains).isPresent();
        }
        if (parent instanceof VariableDeclarator variable) {
            return variable.getType().isPrimitiveType() || depth < MAX_ALIASES && unsafeUse(variable, depth);
        }
        if (parent instanceof MethodCallExpr use) {
            if (use.getScope().orElse(null) == current) {
                return true;
            }
            int position = use.getArguments().indexOf(current);
            return position >= 0 && Types.declaration(use).filter(method -> method.getParameters().size() > position)
                    .map(method -> method.getParameter(position))
                    .filter(parameter -> !parameter.isVarArgs() && parameter.getType().isPrimitiveType()).isPresent();
        }
        if (parent instanceof BinaryExpr operation) {
            Expression other = operation.getLeft() == current ? operation.getRight() : operation.getLeft();
            return switch (operation.getOperator()) {
                case EQUALS, NOT_EQUALS -> canUnbox && primitive(other);
                case PLUS -> canUnbox && (primitive(other) || LocalTypes.typeOf(other).filter(BOXED::contains).isPresent());
                default -> true;
            };
        }
        if (parent instanceof ConditionalExpr choice) {
            if (choice.getCondition() == current) {
                return true;
            }
            Expression other = choice.getThenExpr() == current ? choice.getElseExpr() : choice.getThenExpr();
            return canUnbox && primitive(other) || depth < MAX_ALIASES && unboxed(choice, depth + 1);
        }
        return parent instanceof UnaryExpr || parent instanceof CastExpr cast && cast.getType().isPrimitiveType();
    }

    private static boolean primitive(Expression expression) {
        Expression other = Nodes.unwrap(expression);
        return other.isIntegerLiteralExpr() || other.isLongLiteralExpr() || other.isDoubleLiteralExpr()
                || other.isCharLiteralExpr() || other.isBooleanLiteralExpr()
                || LocalTypes.typeOf(other).filter(PRIMITIVES::contains).isPresent();
    }

    private static boolean primitiveReturn(Node statement) {
        for (Node owner = statement; owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof LambdaExpr) {
                return false;
            }
            if (owner instanceof MethodDeclaration method) {
                return method.getType().isPrimitiveType();
            }
        }
        return false;
    }

    private boolean unsafeUse(VariableDeclarator variable, int depth) {
        if (!(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || ConstantValues.isReassigned(variable)) {
            return false;
        }
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null) {
            return false;
        }
        String name = variable.getNameAsString();
        return block.findFirst(NameExpr.class, use -> use.getNameAsString().equals(name)
                && LocalTypes.findDeclaration(use).orElse(null) == variable
                && !guarded(use, name) && unboxed(use, depth + 1)).isPresent();
    }

    private static boolean guarded(NameExpr use, String name) {
        return Guards.isProven(use, (expression, truth) -> {
            if (!Guards.isNullCheck(expression, name)) {
                return false;
            }
            if (expression instanceof BinaryExpr comparison) {
                return truth == (comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS);
            }
            String predicate = expression.asMethodCallExpr().getNameAsString();
            return truth ? predicate.equals("nonNull") : predicate.equals("isNull");
        }, call -> ASSERTIONS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                && call.getArgument(0).equals(use));
    }
}
