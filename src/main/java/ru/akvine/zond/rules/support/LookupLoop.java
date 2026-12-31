package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.WhileStmt;
import ru.akvine.zond.rules.support.iteration.IterationCursor;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** Сводит разные способы перебора к проверке ключа одного элемента и действиям при совпадении. */
public record LookupLoop(Expression source, Predicate<Expression> element, Expression condition,
                         boolean skipMismatch, boolean stopsAtMatch) {
    public static Optional<LookupLoop> of(ForEachStmt loop) {
        Expression source = Nodes.unwrap(loop.getIterable());
        if (loop.getVariable().getVariables().size() != 1) {
            return Optional.empty();
        }
        return parse(source, named(loop.getVariable().getVariable(0).getNameAsString()), body(loop.getBody()), false)
                .filter(pattern -> source.isNameExpr()
                        || source instanceof FieldAccessExpr field && field.getScope().isThisExpr()
                        || LinearSources.mapView(source) || CollectionProperty.isCollection(source));
    }

    public static Optional<LookupLoop> of(ForStmt loop) {
        if (loop.getInitialization().size() != 1 || loop.getUpdate().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr init)
                || init.getVariables().size() != 1
                || !(loop.getCompare().orElse(null) instanceof BinaryExpr test)
                || test.getOperator() != BinaryExpr.Operator.LESS
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || !(update.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                        || update.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT)) {
            return Optional.empty();
        }
        Predicate<Expression> index = named(init.getVariable(0).getNameAsString());
        if (!index.test(test.getLeft()) || !index.test(update.getExpression())
                || init.getVariable(0).getInitializer().map(IterationBounds::nonNegative).orElse(-1L) != 0L) {
            return Optional.empty();
        }

        Expression bound = Nodes.unwrap(test.getRight());
        if (bound instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getArguments().isEmpty() && call.getScope()
                .filter(value -> LinearSources.isList(value) || CollectionProperty.isList(value)).isPresent()) {
            Expression list = Nodes.unwrap(call.getScope().orElseThrow());
            return parse(list, value -> value instanceof MethodCallExpr get
                    && get.getNameAsString().equals("get") && get.getArguments().size() == 1
                    && index.test(get.getArgument(0)) && get.getScope().map(Nodes::unwrap).filter(list::equals).isPresent(),
                    body(loop.getBody()), false);
        }
        if (bound instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            Expression array = Nodes.unwrap(field.getScope());
            return parse(array, value -> value instanceof ArrayAccessExpr access
                    && array.equals(Nodes.unwrap(access.getName())) && index.test(access.getIndex()),
                    body(loop.getBody()), false);
        }
        return Optional.empty();
    }

    public static Predicate<Expression> named(String variable) {
        return expression -> Nodes.unwrap(expression) instanceof NameExpr name && name.getNameAsString().equals(variable);
    }

    public static Optional<LookupLoop> of(MethodCallExpr call) {
        if (!call.getNameAsString().equals("forEach") || call.getArguments().size() != 1
                || call.getScope().isEmpty() || !(Nodes.unwrap(call.getArgument(0)) instanceof LambdaExpr action)
                || action.getParameters().size() != 1) {
            return Optional.empty();
        }
        Expression source = Nodes.unwrap(call.getScope().orElseThrow());
        if (!LinearSources.isCollection(source) && !CollectionProperty.isCollection(source)) {
            return Optional.empty();
        }
        return parse(source, named(action.getParameter(0).getNameAsString()), body(action.getBody()), true);
    }

    public static Optional<LookupLoop> of(WhileStmt loop) {
        if (!(Nodes.unwrap(loop.getCondition()) instanceof MethodCallExpr test)
                || !test.getArguments().isEmpty() || test.getScope().isEmpty()
                || !test.getNameAsString().equals("hasNext")) {
            return Optional.empty();
        }
        IterationCursor cursor = IterationCursor.find(test.getScope().orElseThrow());
        if (cursor == null || cursor.creation() == null || cursor.creation().getScope().isEmpty()
                || !Integer.valueOf(0).equals(cursor.start()) || !fresh(cursor.creation(), loop)) {
            return Optional.empty();
        }
        Expression source = Nodes.unwrap(cursor.creation().getScope().orElseThrow());
        if (!LinearSources.isCollection(source) && !CollectionProperty.isCollection(source)) {
            return Optional.empty();
        }
        Predicate<Expression> advance = value -> value instanceof MethodCallExpr call
                && call.getNameAsString().equals("next") && call.getArguments().isEmpty()
                && call.getScope().filter(cursor::same).isPresent();
        List<Statement> statements = body(loop.getBody());
        if (statements.isEmpty() || loop.getBody().findAll(MethodCallExpr.class, advance::test).size() != 1) {
            return Optional.empty();
        }
        return parse(source, advance, statements, false);
    }

    /** Созданный до внешнего цикла итератор за все вызовы обойдёт набор только один раз. */
    public static boolean fresh(MethodCallExpr creation, WhileStmt loop) {
        if (!(loop.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Statement previous = null;
        for (Statement statement : block.getStatements()) {
            if (statement == loop) {
                return previous != null && previous.isExpressionStmt() && Nodes.isInside(creation, previous);
            }
            previous = statement;
        }
        return false;
    }

    public static Optional<LookupLoop> parse(Expression source, Predicate<Expression> element,
                                              List<Statement> statements, boolean callback) {
        for (int position = 0; position < statements.size(); position++) {
            Statement statement = statements.get(position);
            if (statement.isExpressionStmt()
                    && statement.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr declaration
                    && declaration.getVariables().size() == 1) {
                VariableDeclarator alias = declaration.getVariable(0);
                if (alias.getInitializer().map(Nodes::unwrap).filter(element).isEmpty()
                        || ConstantValues.isReassigned(alias) || position >= 12) {
                    return Optional.empty();
                }
                element = named(alias.getNameAsString()).or(element);
                continue;
            }
            if (!(statement instanceof IfStmt branch) || branch.getElseStmt().isPresent()) {
                return Optional.empty();
            }
            List<Statement> matched = body(branch.getThenStmt());
            boolean skipMismatch = matched.size() == 1 && skip(matched.getFirst(), callback);
            if (skipMismatch && nullGuard(branch.getCondition(), element)) {
                continue;
            }
            if (skipMismatch) {
                matched = statements.subList(position + 1, statements.size());
            } else if (position + 1 != statements.size()) {
                return Optional.empty();
            }
            if (matched.isEmpty() || skip(matched.getFirst(), callback) || matched.getFirst().isEmptyStmt()) {
                return Optional.empty();
            }
            Statement last = matched.getLast();
            return Optional.of(new LookupLoop(source, element, branch.getCondition(), skipMismatch,
                    !callback && (last.isBreakStmt() || last.isReturnStmt())));
        }
        return Optional.empty();
    }

    public static boolean skip(Statement action, boolean callback) {
        return callback ? action.isReturnStmt() && action.asReturnStmt().getExpression().isEmpty()
                : action.isContinueStmt() && action.asContinueStmt().getLabel().isEmpty();
    }

    public static boolean nullGuard(Expression input, Predicate<Expression> element) {
        Expression condition = Nodes.unwrap(input);
        if (condition instanceof BinaryExpr equality && equality.getOperator() == BinaryExpr.Operator.EQUALS) {
            return equality.getLeft().isNullLiteralExpr() && element.test(equality.getRight())
                    || equality.getRight().isNullLiteralExpr() && element.test(equality.getLeft());
        }
        return condition instanceof MethodCallExpr call && call.getNameAsString().equals("isNull")
                && call.getArguments().size() == 1 && element.test(call.getArgument(0))
                && LibrarySymbols.on(call, "java.util.Objects");
    }

    public static List<Statement> body(Statement statement) {
        return statement.isBlockStmt() ? statement.asBlockStmt().getStatements() : List.of(statement);
    }
}
