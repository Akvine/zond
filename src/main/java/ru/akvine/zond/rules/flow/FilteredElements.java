package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;

/** Элемент списка, прочитанный сразу после filter без map, peek и записи в список. */
public record FilteredElements(VariableDeclarator element, ClassOrInterfaceDeclaration type,
                               LambdaExpr filter, Expression predicate, LambdaExpr comparator) {

    public static Optional<FilteredElements> before(IfStmt choice, VariableDeclarator element) {
        if (element.getInitializer().orElse(null) instanceof MethodCallExpr get
                && get.getNameAsString().equals("get") && get.getArguments().size() == 1
                && get.getArgument(0).isIntegerLiteralExpr() && get.getScope().orElse(null) instanceof NameExpr name
                && LinearSources.isList(name) && ProjectDeclarations.of(choice)
                        .find(element.getType().asString(), element).orElse(null) instanceof ClassOrInterfaceDeclaration type) {
            VariableDeclarator list = LocalTypes.stableLocal(name).orElse(null);
            if (list != null && isImmediateRead(choice, element, list)
                    && list.getInitializer().orElse(null) instanceof MethodCallExpr terminal) {
                return pipeline(element, type, terminal);
            }
        }
        return Optional.empty();
    }

    private static boolean isImmediateRead(IfStmt choice, VariableDeclarator element, VariableDeclarator list) {
        if (!(choice.getParentNode().orElse(null) instanceof BlockStmt block)
                || block.getStatements().isEmpty() || !declares(block.getStatement(0), element)
                || !(block.getParentNode().orElse(null) instanceof IfStmt guard) || guard.getThenStmt() != block
                || !(guard.getCondition() instanceof UnaryExpr not)
                || not.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || !(not.getExpression() instanceof MethodCallExpr empty) || !empty.getNameAsString().equals("isEmpty")
                || !empty.getArguments().isEmpty() || empty.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != list
                || !(guard.getParentNode().orElse(null) instanceof BlockStmt parent)) {
            return false;
        }
        Statement previous = null;
        for (Statement statement : parent.getStatements()) {
            if (statement == guard) {
                return previous != null && declares(previous, list);
            }
            previous = statement;
        }
        return false;
    }

    private static boolean declares(Statement statement, VariableDeclarator variable) {
        return statement.isExpressionStmt()
                && statement.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr declaration
                && declaration.getVariables().size() == 1 && declaration.getVariable(0) == variable;
    }

    private static Optional<FilteredElements> pipeline(VariableDeclarator element, ClassOrInterfaceDeclaration type,
                                                       MethodCallExpr terminal) {
        if (!toList(terminal) || !(terminal.getScope().orElse(null) instanceof MethodCallExpr stage)) {
            return Optional.empty();
        }
        LambdaExpr comparator = null;
        if (stage.getNameAsString().equals("sorted")) {
            if (stage.getArguments().size() != 1 || !(stage.getArgument(0) instanceof LambdaExpr compare)
                    || compare.getParameters().size() != 2 || !(stage.getScope().orElse(null) instanceof MethodCallExpr before)) {
                return Optional.empty();
            }
            comparator = compare;
            stage = before;
        }
        if (!stage.getNameAsString().equals("filter") || stage.getArguments().size() != 1
                || !(stage.getArgument(0) instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || !(stage.getScope().orElse(null) instanceof MethodCallExpr stream)
                || !stream.getNameAsString().equals("stream") || !stream.getArguments().isEmpty()
                || stream.getScope().filter(LinearSources::isCollection).isEmpty()) {
            return Optional.empty();
        }
        Expression test = predicateOf(lambda);
        if (test == null) {
            return Optional.empty();
        }
        return Optional.of(new FilteredElements(element, type, lambda, test, comparator));
    }

    private static boolean toList(MethodCallExpr terminal) {
        return terminal.getNameAsString().equals("toList") && terminal.getArguments().isEmpty()
                || terminal.getNameAsString().equals("collect") && terminal.getArguments().size() == 1
                && terminal.getArgument(0) instanceof MethodCallExpr list && list.getNameAsString().equals("toList")
                && list.getArguments().isEmpty() && MethodCalls.isStaticCallOn(list, "java.util.stream.Collectors");
    }

    private static Expression predicateOf(LambdaExpr lambda) {
        if (lambda.getExpressionBody().isPresent()) {
            return Nodes.unwrap(lambda.getExpressionBody().get());
        }
        if (!(lambda.getBody() instanceof BlockStmt body) || body.getStatements().isEmpty()) {
            return null;
        }
        Statement first = body.getStatement(0);
        if (body.getStatements().size() == 2 && first instanceof IfStmt guard && guard.getElseStmt().isEmpty()
                && body.getStatement(1) instanceof ReturnStmt fallback && fallback.getExpression()
                        .filter(value -> value.isBooleanLiteralExpr() && !value.asBooleanLiteralExpr().getValue()).isPresent()) {
            first = guard.getThenStmt();
            if (first.isBlockStmt() && first.asBlockStmt().getStatements().size() == 1) {
                first = first.asBlockStmt().getStatement(0);
            }
        } else if (body.getStatements().size() != 1) {
            return null;
        }
        return first instanceof ReturnStmt returned ? returned.getExpression().map(Nodes::unwrap).orElse(null) : null;
    }
}
