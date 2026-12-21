package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.List;

/** Проверяет размеры неизменяемых и фиксированных коллекций у каждой константы перечисления. */
public final class EnumCollectionSize {
    private EnumCollectionSize() {
    }

    public static boolean nonEmpty(Expression collection) {
        if (!(collection instanceof MethodCallExpr getter) || getter.getScope().isEmpty()) {
            return false;
        }
        String property = PropertyAccess.readProperty(getter).orElse(null);
        Expression receiver = getter.getScope().get();
        if (property == null || !(LocalTypes.typeOf(receiver)
                .flatMap(name -> ProjectDeclarations.of(receiver).find(name, receiver)).orElse(null)
                instanceof EnumDeclaration type) || type.getConstructors().size() != 1 || type.getEntries().isEmpty()
                || type.getEntries().stream().anyMatch(entry -> !entry.getClassBody().isEmpty())) {
            return false;
        }
        FieldDeclaration field = type.getFieldByName(property).orElse(null);
        if (field == null || !field.isFinal() || field.isStatic() || field.getVariables().size() != 1
                || !readsField(getter, type, property)) {
            return false;
        }
        ConstructorDeclaration constructor = type.getConstructors().getFirst();
        int position = argument(constructor, property);
        return position >= 0 && type.getEntries().stream().allMatch(entry -> entry.getArguments().size() > position
                && fixedNonEmpty(Nodes.unwrap(entry.getArgument(position))));
    }

    private static boolean readsField(MethodCallExpr getter, EnumDeclaration type, String property) {
        List<MethodDeclaration> candidates = type.getMethodsByName(getter.getNameAsString());
        if (candidates.size() != 1 || candidates.getFirst().getBody().isEmpty() || candidates.getFirst().isStatic()
                || !candidates.getFirst().getParameters().isEmpty()) {
            return false;
        }
        List<Statement> body = candidates.getFirst().getBody().get().getStatements();
        return body.size() == 1 && body.getFirst() instanceof ReturnStmt result
                && result.getExpression().map(Nodes::unwrap).filter(value -> field(value, property)).isPresent();
    }

    private static boolean field(Expression value, String property) {
        return value.isNameExpr() && value.asNameExpr().getNameAsString().equals(property)
                || value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr()
                && value.asFieldAccessExpr().getNameAsString().equals(property);
    }

    private static int argument(ConstructorDeclaration constructor, String property) {
        for (Statement statement : constructor.getBody().getStatements()) {
            if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                    && assignment.getOperator() == AssignExpr.Operator.ASSIGN && field(assignment.getTarget(), property)) {
                Node source = LocalTypes.findDeclaration(assignment.getValue()).orElse(null);
                if (source instanceof Parameter parameter && !ConstantValues.isReassigned(parameter)) {
                    return constructor.getParameters().indexOf(parameter);
                }
            }
        }
        return -1;
    }

    public static boolean fixedNonEmpty(Expression expression) {
        if (!(expression instanceof MethodCallExpr factory) || factory.getArguments().isEmpty()) {
            return false;
        }
        String method = factory.getNameAsString();
        if (method.equals("asList") && MethodCalls.isStaticCallOn(factory, "com.google.common.primitives.Chars")
                && factory.getArguments().size() == 1 && factory.getArgument(0) instanceof MethodCallExpr chars
                && chars.getNameAsString().equals("toCharArray") && chars.getArguments().isEmpty()) {
            return chars.getScope().flatMap(ConstantValues::evaluate)
                    .filter(text -> text instanceof String literal && !literal.isEmpty()).isPresent();
        }
        if (method.equals("of") && MethodCalls.isStaticCallOn(factory, "java.util.Map")) {
            return factory.getArguments().size() % 2 == 0;
        }
        return (method.equals("of") && (MethodCalls.isStaticCallOn(factory, "java.util.List")
                || MethodCalls.isStaticCallOn(factory, "java.util.Set"))
                || method.equals("asList") && MethodCalls.isStaticCallOn(factory, "java.util.Arrays"))
                && (factory.getArguments().size() > 1 || factory.getArgument(0).isLiteralExpr());
    }
}
