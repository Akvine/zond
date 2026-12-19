package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** Нормализует for и foreach до проверки ключа одного элемента и действий при совпадении. */
public record LookupLoop(Expression source, Predicate<Expression> element, Expression condition,
                         boolean skipMismatch, boolean stopsAtMatch) {
    public static Optional<LookupLoop> of(ForEachStmt loop) {
        Expression source = Nodes.unwrap(loop.getIterable());
        if (loop.getVariable().getVariables().size() != 1) {
            return Optional.empty();
        }
        return parse(source, named(loop.getVariable().getVariable(0).getNameAsString()), body(loop.getBody()))
                .filter(pattern -> source.isNameExpr()
                        || source instanceof FieldAccessExpr field && field.getScope().isThisExpr()
                        || LinearSources.mapView(source));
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
                && call.getArguments().isEmpty() && call.getScope().filter(LinearSources::isList).isPresent()) {
            Expression list = Nodes.unwrap(call.getScope().orElseThrow());
            return indexed(loop, list, value -> value instanceof MethodCallExpr get
                    && get.getNameAsString().equals("get") && get.getArguments().size() == 1
                    && index.test(get.getArgument(0)) && get.getScope().map(Nodes::unwrap).filter(list::equals).isPresent());
        }
        if (bound instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            Expression array = Nodes.unwrap(field.getScope());
            return indexed(loop, array, value -> value instanceof ArrayAccessExpr access
                    && array.equals(Nodes.unwrap(access.getName())) && index.test(access.getIndex()));
        }
        return Optional.empty();
    }

    public static Predicate<Expression> named(String variable) {
        return expression -> Nodes.unwrap(expression) instanceof NameExpr name && name.getNameAsString().equals(variable);
    }

    private static Optional<LookupLoop> indexed(ForStmt loop, Expression source, Predicate<Expression> access) {
        List<Statement> statements = body(loop.getBody());
        // Item row = rows.get(i) и прямое обращение rows.get(i).id() равнозначны.
        if (!statements.isEmpty() && statements.getFirst().isExpressionStmt()
                && statements.getFirst().asExpressionStmt().getExpression() instanceof VariableDeclarationExpr declaration
                && declaration.getVariables().size() == 1) {
            VariableDeclarator alias = declaration.getVariable(0);
            if (alias.getInitializer().map(Nodes::unwrap).filter(access).isPresent()) {
                return parse(source, named(alias.getNameAsString()).or(access), statements.subList(1, statements.size()));
            }
        }
        return parse(source, access, statements);
    }

    private static Optional<LookupLoop> parse(Expression source, Predicate<Expression> element, List<Statement> body) {
        if (body.isEmpty() || !(body.getFirst() instanceof IfStmt branch) || branch.getElseStmt().isPresent()) {
            return Optional.empty();
        }
        List<Statement> matched = body(branch.getThenStmt());
        boolean skipMismatch = matched.size() == 1 && matched.getFirst().isContinueStmt()
                && matched.getFirst().asContinueStmt().getLabel().isEmpty();
        if (skipMismatch) {
            matched = body.subList(1, body.size());
        } else if (body.size() != 1) {
            return Optional.empty();
        }
        if (matched.isEmpty() || matched.getFirst().isContinueStmt() || matched.getFirst().isEmptyStmt()) {
            return Optional.empty();
        }
        Statement last = matched.getLast();
        return Optional.of(new LookupLoop(source, element, branch.getCondition(), skipMismatch,
                last.isBreakStmt() || last.isReturnStmt()));
    }

    private static List<Statement> body(Statement statement) {
        return statement.isBlockStmt() ? statement.asBlockStmt().getStatements() : List.of(statement);
    }
}
