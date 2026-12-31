package ru.akvine.zond.loaders;

import com.github.javaparser.ParseResult;
import com.github.javaparser.Position;
import com.github.javaparser.Problem;
import com.github.javaparser.TokenRange;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.TryStmt;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** JavaParser строит дерево безымянной переменной, но валидатор Java 21 считает '_' ключевым словом. */
public final class UnnamedBindings {
    private static final String RESERVED = "'_' is a reserved keyword.";

    private UnnamedBindings() {
    }

    /** Разрешаем только замечания, которым один в один соответствуют допустимые объявления в AST. */
    public static ParseResult<CompilationUnit> accept(ParseResult<CompilationUnit> parsed) {
        if (parsed.isSuccessful() || parsed.getResult().isEmpty() || parsed.getProblems().isEmpty()) {
            return parsed;
        }
        Set<Position> errors = new HashSet<>();
        for (Problem problem : parsed.getProblems()) {
            if (problem.getCause().isPresent() || !RESERVED.equals(problem.getMessage())) {
                return parsed;
            }
            Position position = problem.getLocation().flatMap(TokenRange::toRange)
                    .filter(range -> range.begin.equals(range.end)).map(range -> range.begin).orElse(null);
            if (position == null || !errors.add(position)) {
                return parsed;
            }
        }
        CompilationUnit unit = parsed.getResult().orElseThrow();
        for (SimpleName name : unit.findAll(SimpleName.class, item -> "_".equals(item.getIdentifier()))) {
            if (!allowed(name) || !errors.remove(name.getBegin().orElse(null))) {
                return parsed;
            }
        }
        return errors.isEmpty()
                ? new ParseResult<>(unit, List.of(), parsed.getCommentsCollection().orElse(null)) : parsed;
    }

    public static boolean allowed(SimpleName name) {
        Node declaration = name.getParentNode().orElse(null);
        if (declaration instanceof TypePatternExpr pattern) {
            return pattern.getName() == name;
        }
        if (declaration instanceof Parameter parameter && parameter.getName() == name) {
            Node scope = parameter.getParentNode().orElse(null);
            return scope instanceof LambdaExpr || scope instanceof CatchClause;
        }
        if (!(declaration instanceof VariableDeclarator variable) || variable.getName() != name
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr expression)) {
            return false;
        }
        Node scope = expression.getParentNode().orElse(null);
        if (scope instanceof ForEachStmt loop) {
            return loop.getVariable() == expression && expression.getVariables().size() == 1
                    && variable.getInitializer().isEmpty();
        }
        return variable.getInitializer().isPresent() && (scope instanceof ExpressionStmt
                || scope instanceof ForStmt loop && loop.getInitialization().stream().anyMatch(item -> item == expression)
                || scope instanceof TryStmt guarded && guarded.getResources().stream().anyMatch(item -> item == expression));
    }
}
