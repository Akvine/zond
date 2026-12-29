package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;

/** Отбрасывает только заведомо несовместимые перегрузки с функциональными параметрами. */
public final class LambdaArguments {
    public record Contract(int arity, boolean returnsValue) {
    }

    private LambdaArguments() {
    }

    public static boolean compatible(MethodDeclaration method, MethodCallExpr call) {
        for (int i = 0; i < call.getArguments().size(); i++) {
            if (!(Nodes.unwrap(call.getArgument(i)) instanceof LambdaExpr lambda)) {
                continue;
            }
            if (method.getType().isVoidType() && needsValue(call)) {
                return false;
            }
            if (method.getParameters().isEmpty()) {
                return false;
            }
            Type parameter = method.getParameter(Math.min(i, method.getParameters().size() - 1)).getType();
            Contract contract = contract(parameter);
            if (contract != null && !accepts(contract, lambda)) {
                return false;
            }
        }
        return true;
    }

    private static boolean needsValue(MethodCallExpr call) {
        Node parent = call.getParentNode().orElse(null);
        return parent instanceof VariableDeclarator || parent instanceof ReturnStmt || parent instanceof Expression;
    }

    public static boolean returnsValue(Type target) {
        Contract contract = contract(target);
        return contract != null && contract.returnsValue();
    }

    public static Contract contract(Type parameter) {
        if (!(parameter instanceof ClassOrInterfaceType type)) {
            return null;
        }
        String name = type.getNameWithScope();
        TypeDeclaration<?> declaration = ProjectDeclarations.of(type).find(name, type).orElse(null);
        if (declaration != null) {
            MethodDeclaration method = abstractMethod(declaration);
            return method == null ? null : new Contract(method.getParameters().size(), !method.getType().isVoidType());
        }
        if (type.getScope().isEmpty()) {
            name = type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                    .filter(imported -> !imported.isAsterisk() && !imported.isStatic()
                            && imported.getName().getIdentifier().equals(type.getNameAsString()))
                    .map(imported -> imported.getNameAsString()).findFirst().orElse(name);
        }
        if (name.contains(".") && !name.startsWith("java.util.function.")
                && !name.equals("java.lang.Runnable") && !name.equals("java.util.concurrent.Callable")
                && !name.equals("java.util.Comparator")) {
            return null;
        }
        return switch (type.getNameAsString()) {
            case "Runnable" -> new Contract(0, false);
            case "Supplier", "Callable", "IntSupplier", "LongSupplier", "DoubleSupplier", "BooleanSupplier" ->
                    new Contract(0, true);
            case "Consumer", "IntConsumer", "LongConsumer", "DoubleConsumer" -> new Contract(1, false);
            case "Function", "Predicate", "UnaryOperator", "IntFunction", "DoubleFunction", "LongFunction",
                    "ToIntFunction", "ToDoubleFunction", "ToLongFunction", "IntPredicate", "LongPredicate", "DoublePredicate",
                    "IntUnaryOperator", "DoubleUnaryOperator", "LongUnaryOperator", "IntToLongFunction",
                    "IntToDoubleFunction", "LongToDoubleFunction", "LongToIntFunction", "DoubleToLongFunction",
                    "DoubleToIntFunction" -> new Contract(1, true);
            case "BiConsumer", "ObjIntConsumer", "ObjLongConsumer", "ObjDoubleConsumer" -> new Contract(2, false);
            case "BiFunction", "BiPredicate", "BinaryOperator", "Comparator", "IntBinaryOperator", "LongBinaryOperator",
                    "DoubleBinaryOperator", "ToIntBiFunction", "ToLongBiFunction", "ToDoubleBiFunction" -> new Contract(2, true);
            default -> null;
        };
    }

    public static MethodDeclaration abstractMethod(TypeDeclaration<?> owner) {
        if (!(owner instanceof ClassOrInterfaceDeclaration type) || !type.isInterface()
                || !type.getExtendedTypes().isEmpty()) {
            return null;
        }
        List<MethodDeclaration> methods = type.getMethods().stream()
                .filter(method -> method.getBody().isEmpty() && !method.isStatic()).toList();
        return methods.size() == 1 ? methods.getFirst() : null;
    }

    private static boolean accepts(Contract contract, LambdaExpr lambda) {
        if (contract.arity() != lambda.getParameters().size()) {
            return false;
        }
        if (lambda.getBody() instanceof BlockStmt block) {
            for (ReturnStmt exit : block.findAll(ReturnStmt.class)) {
                if (belongsTo(exit, lambda) && exit.getExpression().isPresent() != contract.returnsValue()) {
                    return false;
                }
            }
            if (!contract.returnsValue() || block.getStatements().isEmpty()) {
                return !contract.returnsValue();
            }
            Statement last = block.getStatement(block.getStatements().size() - 1);
            // throw или бесконечный цикл совместимы с обоими контрактами.
            return !last.isExpressionStmt() && !last.isEmptyStmt() && !last.isAssertStmt();
        }
        if (contract.returnsValue()) {
            return true;
        }
        Expression value = lambda.getExpressionBody().orElseThrow();
        if (value.isUnaryExpr()) {
            return switch (value.asUnaryExpr().getOperator()) {
                case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                default -> false;
            };
        }
        return value.isMethodCallExpr() || value.isAssignExpr() || value.isObjectCreationExpr();
    }

    private static boolean belongsTo(ReturnStmt exit, LambdaExpr lambda) {
        Node current = exit.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>) && !(current instanceof LambdaExpr)) {
            current = current.getParentNode().orElse(null);
        }
        return current == lambda;
    }
}
