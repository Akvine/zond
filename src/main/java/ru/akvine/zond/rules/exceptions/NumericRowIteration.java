package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

/** Обход всего списка. Ограничение по типу допускается только для того же приведения, что и при записи. */
public record NumericRowIteration(MethodCallExpr loop, LambdaExpr lambda, CastExpr cast) {
    public static NumericRowIteration of(MethodCallExpr site, ClassOrInterfaceDeclaration row, ProjectClasses classes) {
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr lambda) {
                if (lambda.getParameters().size() != 1
                        || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)
                        || !call.getNameAsString().equals("forEach") || call.getArguments().size() != 1
                        || !singleIteration(call, lambda)) {
                    return null;
                }
                CastExpr cast = elementCast(lambda, row, classes);
                return cast == null ? null : new NumericRowIteration(call, lambda, cast);
            }
        }
        return null;
    }

    private static boolean singleIteration(MethodCallExpr call, LambdaExpr lambda) {
        VariableDeclarator rows = call.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
        Node method = Nodes.enclosingCallable(call).orElse(null);
        if (rows == null || method == null || lambda.getBody().findFirst(ReturnStmt.class).isPresent()
                || ConstantValues.isReassigned(lambda.getParameter(0))) {
            return false;
        }
        for (NameExpr use : method.findAll(NameExpr.class)) {
            if (same(use, rows) && call.getScope().orElse(null) != use) {
                return false;
            }
        }
        return true;
    }

    private static CastExpr elementCast(LambdaExpr lambda, ClassOrInterfaceDeclaration row, ProjectClasses classes) {
        Parameter element = lambda.getParameter(0);
        CastExpr found = null;
        for (NameExpr use : lambda.getBody().findAll(NameExpr.class)) {
            if (!same(use, element)) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof InstanceOfExpr) {
                continue;
            }
            if (!(parent instanceof CastExpr cast) || !cast.getType().isClassOrInterfaceType()) {
                return null;
            }
            if (classes.resolve(cast.getType().asClassOrInterfaceType()).orElse(null) == row) {
                if (found != null) {
                    return null;
                }
                found = cast;
            }
        }
        return found;
    }

    public boolean covers(MethodCallExpr check, MethodDeclaration method, ClassOrInterfaceDeclaration row,
                          ProjectClasses classes) {
        if (check.getArguments().size() != 1 || Nodes.unwrap(check.getArgument(0)) != cast
                || !NumericGuardFlow.required(loop, method, false) || !NumericErrorResults.collects(check, method)
                || !(lambda.getBody() instanceof BlockStmt block) || block.getStatements().size() != 1) {
            return false;
        }
        Statement current = block.getStatement(0);
        while (current instanceof IfStmt choice && Nodes.unwrap(choice.getCondition()) instanceof InstanceOfExpr test
                && same(test.getExpression(), lambda.getParameter(0)) && test.getType().isClassOrInterfaceType()) {
            ClassOrInterfaceDeclaration selected = classes.resolve(test.getType().asClassOrInterfaceType()).orElse(null);
            if (selected == row) {
                return choice.getThenStmt() instanceof BlockStmt selectedBody
                        && selectedBody.getStatements().size() == 2 && Nodes.isInside(check, selectedBody.getStatement(0));
            }
            if (selected == null || selected.isInterface() || classes.subclasses(selected).stream().anyMatch(type -> type == row)) {
                return false;
            }
            current = choice.getElseStmt().orElse(null);
        }
        return false;
    }

    public VariableDeclarator rowVariable() {
        return cast.getParentNode().orElse(null) instanceof VariableDeclarator variable
                && variable.getInitializer().orElse(null) == cast ? variable : null;
    }

    public static boolean readsList(MethodCallExpr getter, MethodCallExpr loop) {
        Node parent = getter.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            return call.getScope().orElse(null) == getter && call.getArguments().isEmpty() && call.getNameAsString().equals("size");
        }
        return loop != null && parent instanceof VariableDeclarator list
                && loop.getScope().flatMap(LocalTypes::stableLocal).orElse(null) == list;
    }

    private static boolean same(Expression value, Node expected) {
        return Nodes.unwrap(value) instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) == expected;
    }
}
