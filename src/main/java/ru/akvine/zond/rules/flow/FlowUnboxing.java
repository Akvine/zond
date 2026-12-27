package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.ArrayCreationLevel;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.resolution.declarations.ResolvedMethodLikeDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

/** Контексты неявной распаковки JLS 5.1.8. Проверяются только для известного null на текущем пути. */
public final class FlowUnboxing {
    private static final Set<String> PRIMITIVES = Set.of(
            "byte", "short", "int", "long", "char", "float", "double", "boolean");
    private static final Set<String> NUMBERS = Set.of(
            "Byte", "Short", "Integer", "Long", "Character", "Float", "Double");

    private FlowUnboxing() {
    }

    public static boolean required(Expression source) {
        if (source instanceof EnclosedExpr || source.isNullLiteralExpr() || source.isUnaryExpr()
                || source.isBinaryExpr() || source instanceof CastExpr cast && cast.getType().isPrimitiveType()) {
            return false;
        }
        Expression current = source;
        while (current.getParentNode().orElse(null) instanceof EnclosedExpr enclosed) {
            current = enclosed;
        }
        Node parent = current.getParentNode().orElse(null);
        if (parent instanceof BinaryExpr binary) {
            return operator(binary, current);
        }
        if (parent instanceof AssignExpr assignment && (assignment.getValue() == current
                || assignment.getOperator() != AssignExpr.Operator.ASSIGN)) {
            String type = type(assignment.getTarget());
            return PRIMITIVES.contains(type) || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                    && (NUMBERS.contains(type) || type.equals("Boolean"));
        }
        if (parent instanceof ConditionalExpr choice) {
            if (choice.getCondition() == current) {
                return true;
            }
            String other = type(choice.getThenExpr() == current ? choice.getElseExpr() : choice.getThenExpr());
            String own = type(source);
            return PRIMITIVES.contains(other) && (NUMBERS.contains(own) || own.equals("Boolean"))
                    || NUMBERS.contains(other) && NUMBERS.contains(own) && !own.equals(other);
        }
        if (parent instanceof ArrayInitializerExpr items) {
            return primitiveElements(items);
        }
        if (parent instanceof ReturnStmt result) {
            MethodDeclaration method = result.findAncestor(MethodDeclaration.class).orElse(null);
            return method != null && method.getType().isPrimitiveType()
                    && result.findAncestor(LambdaExpr.class).filter(lambda -> Nodes.isInside(lambda, method)).isEmpty();
        }
        if (parent instanceof MethodCallExpr call) {
            return call.getScope().orElse(null) != current
                    && primitiveParameter(call, current, Types.bytecodeMethod(call).orElse(null));
        }
        if (parent instanceof ObjectCreationExpr creation && creation.getScope().orElse(null) != current) {
            return constructor(creation, current);
        }
        return parent instanceof VariableDeclarator variable && variable.getType().isPrimitiveType()
                || parent instanceof CastExpr cast && cast.getType().isPrimitiveType()
                || parent instanceof UnaryExpr
                || parent instanceof ArrayAccessExpr read && read.getIndex() == current
                || parent instanceof ArrayCreationLevel
                || parent instanceof IfStmt branch && branch.getCondition() == current
                || parent instanceof ForStmt loop && loop.getCompare().orElse(null) == current
                || parent instanceof WhileStmt || parent instanceof DoStmt;
    }

    private static boolean operator(BinaryExpr binary, Expression current) {
        Expression other = binary.getLeft() == current ? binary.getRight() : binary.getLeft();
        return switch (binary.getOperator()) {
            case EQUALS, NOT_EQUALS -> PRIMITIVES.contains(type(other));
            case PLUS -> numeric(current) && numeric(other);
            default -> true;
        };
    }

    private static boolean numeric(Expression expression) {
        String name = type(expression);
        return NUMBERS.contains(name) || !name.equals("boolean") && PRIMITIVES.contains(name);
    }

    private static String type(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof ArrayAccessExpr cell) {
            String array = LocalTypes.typeOf(cell.getName()).orElse("");
            if (array.endsWith("[]")) {
                return array.substring(0, array.length() - 2);
            }
        }
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("valueOf")
                && call.getScope().isPresent()) {
            String name = Nodes.text(call.getScope().get());
            name = name.substring(name.lastIndexOf('.') + 1);
            if ((NUMBERS.contains(name) || name.equals("Boolean"))
                    && LibrarySymbols.qualified(call, "java.lang." + name)) {
                return name;
            }
        }
        String inferred = LocalTypes.typeOf(value).orElse("");
        if ((NUMBERS.contains(inferred) || inferred.equals("Boolean"))
                && !LibraryTypes.compatible(value, inferred, "java.lang." + inferred)) {
            return "";
        }
        return inferred;
    }

    private static boolean primitiveElements(ArrayInitializerExpr items) {
        int depth = 1;
        Node owner = items.getParentNode().orElse(null);
        while (owner instanceof ArrayInitializerExpr nested) {
            depth++;
            owner = nested.getParentNode().orElse(null);
        }
        return owner instanceof VariableDeclarator variable && variable.getType().getArrayLevel() == depth
                && variable.getType().getElementType().isPrimitiveType()
                || owner instanceof ArrayCreationExpr array && array.getLevels().size() == depth
                && array.getElementType().isPrimitiveType();
    }

    private static boolean constructor(ObjectCreationExpr creation, Expression argument) {
        TypeDeclaration<?> declaration = ProjectDeclarations.of(creation)
                .find(creation.getType().getNameWithScope(), creation).orElse(null);
        int count = creation.getArguments().size();
        if (declaration instanceof RecordDeclaration record && record.getParameters().size() == count
                && record.getConstructors().isEmpty()) {
            int index = position(creation, argument);
            return index < count && record.getParameter(index).getType().isPrimitiveType()
                    && !record.getParameter(index).isVarArgs();
        }
        if (declaration instanceof ClassOrInterfaceDeclaration type) {
            List<ConstructorDeclaration> candidates = type.getConstructors().stream()
                    .filter(candidate -> candidate.getParameters().size() == count
                            || candidate.getParameters().stream().anyMatch(parameter -> parameter.isVarArgs()))
                    .toList();
            int index = position(creation, argument);
            if (candidates.size() == 1 && candidates.getFirst().getParameters().size() > index) {
                return !candidates.getFirst().getParameter(index).isVarArgs()
                        && candidates.getFirst().getParameter(index).getType().isPrimitiveType();
            }
        }
        try {
            return primitiveParameter(creation, argument, creation.resolve());
        } catch (RuntimeException | StackOverflowError unresolved) {
            return false;
        }
    }

    private static int position(NodeWithArguments<?> call, Expression argument) {
        int index = 0;
        while (index < call.getArguments().size() && call.getArgument(index) != argument) {
            index++;
        }
        return index;
    }

    private static boolean primitiveParameter(NodeWithArguments<?> call, Expression argument,
                                              ResolvedMethodLikeDeclaration method) {
        int index = position(call, argument);
        if (index == call.getArguments().size() || method == null) {
            return false;
        }
        try {
            int count = method.getNumberOfParams();
            if (index < count && !method.getParam(index).isVariadic()) {
                return method.getParam(index).getType().isPrimitive();
            }
            if (count > 0 && method.getParam(count - 1).isVariadic() && !type(argument).endsWith("[]")) {
                ResolvedType array = method.getParam(count - 1).getType();
                return array.isArray() && array.asArrayType().getComponentType().isPrimitive();
            }
        } catch (RuntimeException unresolved) {
            // Отсутствующая зависимость не даёт подтвердить перегрузку.
            return false;
        }
        return false;
    }
}
