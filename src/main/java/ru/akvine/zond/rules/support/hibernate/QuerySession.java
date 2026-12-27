package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Связь между созданием запроса, сменой режима и выполнением. Настройки сами запрос не запускают. */
public final class QuerySession {
    private static final int MAX_STEPS = 32;
    private static final Set<String> FACTORIES = Set.of("createQuery", "createNativeQuery", "createSelectionQuery",
            "createMutationQuery", "createNativeMutationQuery", "createNamedQuery", "createSQLQuery", "prepareStatement");

    private QuerySession() {
    }

    public static Optional<MethodCallExpr> factory(MethodCallExpr operation) {
        Expression receiver = operation.getScope().orElse(null);
        for (int step = 0; receiver != null && step < MAX_STEPS; step++) {
            Expression current = Nodes.unwrap(receiver);
            if (current.isNameExpr()) {
                receiver = LocalTypes.stableLocal(current).flatMap(VariableDeclarator::getInitializer).orElse(null);
            } else if (current instanceof MethodCallExpr call) {
                String name = call.getNameAsString();
                if (FACTORIES.contains(name)) {
                    return call.getScope().isPresent() && !call.getArguments().isEmpty()
                            ? Optional.of(call) : Optional.empty();
                }
                if (!DaoApi.option(name) && !DaoApi.jpaBinding(name)) {
                    return Optional.empty();
                }
                receiver = call.getScope().orElse(null);
            } else {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    public static Optional<MethodCallExpr> option(MethodCallExpr terminal, String name) {
        return option(terminal, candidate -> candidate.getNameAsString().equals(name));
    }

    public static Optional<MethodCallExpr> option(MethodCallExpr terminal, Predicate<MethodCallExpr> matches) {
        MethodCallExpr factory = factory(terminal).orElse(null);
        MethodDeclaration owner = terminal.findAncestor(MethodDeclaration.class).orElse(null);
        if (factory == null || owner == null) {
            return Optional.empty();
        }
        MethodCallExpr latest = null;
        for (MethodCallExpr candidate : owner.findAll(MethodCallExpr.class)) {
            if (!matches.test(candidate) || !reaches(candidate, terminal)
                    || factory(candidate).orElse(null) != factory) {
                continue;
            }
            if (latest == null || latest.getEnd().flatMap(end -> candidate.getEnd().map(end::isBefore)).orElse(false)) {
                latest = candidate;
            }
        }
        if (latest == null || Branches.isConditionalBefore(latest, terminal)) {
            return Optional.empty();
        }
        return Optional.of(latest);
    }

    private static boolean reaches(MethodCallExpr option, MethodCallExpr read) {
        if (Evidence.before(option, read)) {
            return Nodes.enclosingCallable(option).orElse(null) == Nodes.enclosingCallable(read).orElse(null)
                    && option.findAncestor(LambdaExpr.class).orElse(null)
                    == read.findAncestor(LambdaExpr.class).orElse(null);
        }
        return read.getScope().filter(scope -> option == scope || Nodes.isInside(option, scope)).isPresent();
    }

    public static boolean effective(MethodCallExpr option) {
        return executions(option).findAny().isPresent();
    }

    public static Stream<MethodCallExpr> executions(MethodCallExpr option) {
        return executions(option, call -> call.getNameAsString().equals(option.getNameAsString()));
    }

    public static Stream<MethodCallExpr> executions(MethodCallExpr option, Predicate<MethodCallExpr> matches) {
        MethodDeclaration owner = option.findAncestor(MethodDeclaration.class).orElse(null);
        if (owner == null || factory(option).isEmpty()) {
            return Stream.empty();
        }
        return owner.findAll(MethodCallExpr.class).stream()
                .filter(terminal -> DaoApi.jpaExecution(terminal.getNameAsString()))
                .filter(terminal -> option(terminal, matches).orElse(null) == option);
    }
}
