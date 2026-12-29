package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

/** Часть предиката, истинная для каждого элемента данной группы. Пустое имя означает сам элемент. */
public record ElementNullTest(String member, boolean getter, boolean isNull, Expression check) {
    private static final String OBJECTS = "java.util.Objects";
    private static final int MAX_NESTING = 12;

    public static List<ElementNullTest> from(StreamSelection.Condition condition) {
        Expression predicate = condition.predicate();
        if (predicate instanceof MethodReferenceExpr reference) {
            String method = reference.getIdentifier();
            if ((method.equals("isNull") || method.equals("nonNull")) && objects(reference)) {
                return List.of(new ElementNullTest("", false, condition.truth() == method.equals("isNull"), reference));
            }
        }
        if (!(predicate instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || ConstantValues.isReassigned(lambda.getParameter(0))) {
            return List.of();
        }
        Expression test = lambda.getExpressionBody().orElse(null);
        if (lambda.getBody() instanceof BlockStmt block && block.getStatements().size() == 1
                && block.getStatement(0) instanceof ReturnStmt result) {
            test = result.getExpression().orElse(null);
        }
        if (test == null) {
            return List.of();
        }
        List<ElementNullTest> checks = new ArrayList<>();
        collect(test, condition.truth(), lambda.getParameter(0), checks, MAX_NESTING);
        return checks;
    }

    public static boolean objects(MethodReferenceExpr reference) {
        Expression scope = reference.getScope();
        String type = Nodes.text(scope);
        return type.equals(OBJECTS) || type.equals("Objects") && LocalTypes.findDeclaration(scope, type).isEmpty()
                && LibraryTypes.imported(scope, OBJECTS, type) && LibraryTypes.compatible(scope, type, OBJECTS);
    }

    public static void collect(Expression test, boolean truth, Parameter parameter, List<ElementNullTest> checks, int depth) {
        if (depth <= 0) {
            return;
        }
        Expression expression = Nodes.unwrap(test);
        if (expression instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            collect(unary.getExpression(), !truth, parameter, checks, depth - 1);
            return;
        }
        if (expression instanceof BinaryExpr relation) {
            BinaryExpr.Operator operator = relation.getOperator();
            if (truth && operator == BinaryExpr.Operator.AND || !truth && operator == BinaryExpr.Operator.OR) {
                collect(relation.getLeft(), truth, parameter, checks, depth - 1);
                collect(relation.getRight(), truth, parameter, checks, depth - 1);
                return;
            }
            if (operator != BinaryExpr.Operator.EQUALS && operator != BinaryExpr.Operator.NOT_EQUALS) {
                return;
            }
            Expression left = Nodes.unwrap(relation.getLeft());
            Expression right = Nodes.unwrap(relation.getRight());
            if (left.isNullLiteralExpr() || right.isNullLiteralExpr()) {
                add(left.isNullLiteralExpr() ? right : left, truth == (operator == BinaryExpr.Operator.EQUALS), parameter, checks);
            }
        } else if (expression instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("isNull") || call.getNameAsString().equals("nonNull"))
                && LibrarySymbols.qualified(call, OBJECTS)) {
            add(Nodes.unwrap(call.getArgument(0)), truth == call.getNameAsString().equals("isNull"), parameter, checks);
        }
    }

    public static void add(Expression read, boolean isNull, Parameter parameter, List<ElementNullTest> checks) {
        Expression receiver = read;
        String member = "";
        if (read instanceof FieldAccessExpr field) {
            receiver = Nodes.unwrap(field.getScope());
            member = field.getNameAsString();
        } else if (read instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            receiver = Nodes.unwrap(call.getScope().get());
            member = call.getNameAsString();
        }
        if (receiver.isNameExpr() && LocalTypes.findDeclaration(receiver).orElse(null) == parameter) {
            checks.add(new ElementNullTest(member, read instanceof MethodCallExpr, isNull, read));
        }
    }

    public String key(String parameter) {
        return member.isEmpty() ? parameter : parameter + "." + member + (getter ? "()" : "");
    }
}
