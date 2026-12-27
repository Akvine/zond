package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Цепочка операторов от конкретного обработчика к источнику, включая локальные псевдонимы. */
public final class ReactiveExecution {
    private static final int MAX_LINKS = 32;
    private static final Set<String> ELASTIC = Set.of("boundedElastic", "newBoundedElastic", "elastic", "newElastic");
    private static final Set<String> ASYNC_BOUNDARIES = Set.of(
            "delayElement", "delayElements", "delaySequence", "interval", "delay", "bodyToMono", "bodyToFlux",
            "exchangeToMono", "exchangeToFlux");

    private ReactiveExecution() {}

    public static Expression initializer(Expression reference) {
        Node declaration = LocalTypes.findDeclaration(reference).orElse(null);
        if (!(declaration instanceof VariableDeclarator variable)) {
            return null;
        }
        if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (!field.isFinal()) {
                return null;
            }
        } else if (ConstantValues.isReassigned(variable)) {
            return assignedBefore(variable, reference);
        }
        return variable.getInitializer().map(Nodes::unwrap).orElse(null);
    }

    /** Только безусловное присваивание в том же блоке. Разные пути не склеиваются в одну цепочку. */
    private static Expression assignedBefore(VariableDeclarator variable, Expression reference) {
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || reference.findAncestor(BlockStmt.class).orElse(null) != block) {
            return null;
        }
        Expression current = variable.getInitializer().orElse(null);
        for (Statement statement : block.getStatements()) {
            if (Nodes.isInside(reference, statement)) {
                if (writes(statement, variable)) {
                    return null;
                }
                return current == null ? null : Nodes.unwrap(current);
            }
            if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr write
                    && writesTo(write, variable) && write.getOperator() == AssignExpr.Operator.ASSIGN) {
                current = write.getValue();
            } else if (writes(statement, variable)) {
                current = null;
            }
        }
        return null;
    }

    private static boolean writes(Statement statement, VariableDeclarator variable) {
        return statement.findFirst(AssignExpr.class, write -> writesTo(write, variable)).isPresent();
    }

    private static boolean writesTo(AssignExpr write, VariableDeclarator variable) {
        return write.getTarget() instanceof NameExpr name && name.getNameAsString().equals(variable.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == variable;
    }

    public static List<MethodCallExpr> upstream(Expression expression) {
        List<MethodCallExpr> steps = new ArrayList<>();
        Expression current = expression;
        for (int i = 0; current != null && i < MAX_LINKS; i++) {
            current = Nodes.unwrap(current);
            if (current instanceof MethodCallExpr call) {
                steps.add(call);
                current = call.getScope().orElse(null);
            } else if (current.isNameExpr() || current.isFieldAccessExpr()) {
                current = initializer(current);
            } else {
                break;
            }
        }
        return steps;
    }

    /** publishOn меняет последующие обработчики, subscribeOn определяет поток подписки у источника. */
    public static boolean allowsBlocking(MethodCallExpr callback) {
        MethodCallExpr subscription = null;
        for (MethodCallExpr step : upstream(callback)) {
            String name = step.getNameAsString();
            if (name.equals("publishOn")) {
                if (!scheduler(step, Set.of("immediate"))) {
                    return scheduler(step, ELASTIC);
                }
            } else if (ASYNC_BOUNDARIES.contains(name)) {
                return false;
            } else if (name.equals("subscribeOn")) {
                // У самого источника действует ближайший к нему subscribeOn.
                subscription = step;
            }
        }
        if (subscription != null) {
            return scheduler(subscription, ELASTIC);
        }
        return scheduledDownstream(callback, MAX_LINKS);
    }

    public static boolean scheduler(MethodCallExpr operator, Set<String> factories) {
        if (operator.getArguments().isEmpty()) {
            return false;
        }
        Expression current = Nodes.unwrap(operator.getArgument(0));
        for (int i = 0; current != null && i < MAX_LINKS; i++) {
            if (current instanceof MethodCallExpr call) {
                if (!factories.contains(call.getNameAsString())) {
                    return false;
                }
                if (call.getScope().isPresent()) {
                    String owner = call.getScope().get().toString();
                    return owner.equals("Schedulers") || owner.equals("reactor.core.scheduler.Schedulers");
                }
                return call.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .anyMatch(declaration -> declaration.isStatic() && declaration.getNameAsString().equals(
                                "reactor.core.scheduler.Schedulers" + (declaration.isAsterisk() ? "" : "." + call.getNameAsString()))))
                        .isPresent();
            }
            current = initializer(current);
        }
        return false;
    }

    /** Локальный промежуточный publisher безопасен только при переносе всех его подписок. */
    public static boolean scheduledDownstream(Expression expression, int remaining) {
        if (remaining <= 0) {
            return false;
        }
        Node parent = expression.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr next && next.getScope().orElse(null) == expression) {
            if (next.getNameAsString().equals("subscribeOn")) {
                return scheduler(next, ELASTIC);
            }
            return scheduledDownstream(next, remaining - 1);
        }
        if (!(parent instanceof VariableDeclarator variable)
                || variable.getParentNode().orElse(null) instanceof FieldDeclaration || ConstantValues.isReassigned(variable)) {
            return false;
        }
        Node owner = Nodes.enclosingCallable(variable).orElse(null);
        if (owner == null) {
            return false;
        }
        boolean found = false;
        for (NameExpr use : owner.findAll(NameExpr.class, name -> name.getNameAsString().equals(variable.getNameAsString()))) {
            if (LocalTypes.findDeclaration(use).orElse(null) == variable) {
                if (!scheduledDownstream(use, remaining - 1)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }
}
