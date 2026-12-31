package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryOptions;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/** Fetch относится к конкретному Root, который был создан у данного CriteriaQuery. */
public final class CriteriaFetches {
    private static final Set<String> STEPS = Set.of("select", "distinct", "where", "orderBy", "having", "groupBy");
    private final ProjectClasses classes;
    private final QueryOptions options;

    public record Selection(ClassOrInterfaceDeclaration entity, Set<String> paths) {
    }

    public CriteriaFetches(ProjectClasses classes, QueryOptions options) {
        this.classes = classes;
        this.options = options;
    }

    public Selection selection(Expression statement, MethodCallExpr factory) {
        Expression target = query(statement);
        if (!(target instanceof MethodCallExpr source) || !source.getNameAsString().equals("createQuery")) {
            return null;
        }
        Node scope = Nodes.enclosingCallable(factory).orElse(null);
        if (scope == null) {
            return null;
        }
        ClassOrInterfaceDeclaration entity = source.getArguments().size() == 1
                ? entity(source.getArgument(0)) : null;
        Set<String> paths = new HashSet<>();
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("fetch") || !Evidence.before(call, factory)
                    || !QueryOptions.dominates(call, factory)
                    || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            Deque<String> parts = new ArrayDeque<>();
            MethodCallExpr from = root(call, parts);
            if (from != null && from.getNameAsString().equals("from") && from.getArguments().size() == 1
                    && from.getScope().isPresent() && query(from.getScope().get()) == target) {
                if (entity == null) {
                    entity = entity(from.getArgument(0));
                }
                paths.add(String.join(".", parts));
            }
        }
        return new Selection(entity, Set.copyOf(paths));
    }

    public ClassOrInterfaceDeclaration entity(Expression argument) {
        return argument.toClassExpr().flatMap(type -> type.getType().toClassOrInterfaceType())
                .flatMap(classes::resolve).orElse(null);
    }

    public Expression query(Expression input) {
        Expression current = options.value(input);
        for (int step = 0; step < 16 && current instanceof MethodCallExpr call && call.getScope().isPresent()
                && STEPS.contains(call.getNameAsString()); step++) {
            current = options.value(call.getScope().get());
        }
        return current;
    }

    public MethodCallExpr root(MethodCallExpr fetch, Deque<String> parts) {
        Expression current = fetch;
        for (int step = 0; step < 12 && current instanceof MethodCallExpr call; step++) {
            if (!call.getNameAsString().equals("fetch")) {
                return call;
            }
            if (call.getScope().isEmpty() || call.getArguments().isEmpty()) {
                return null;
            }
            String name = attribute(call.getArgument(0), classes);
            if (name == null) {
                return null;
            }
            parts.addFirst(name);
            current = options.value(call.getScope().get());
        }
        return null;
    }

    public static String attribute(Expression argument, ProjectClasses classes) {
        Expression value = LocalTypes.initialExpression(argument);
        if (value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isNameExpr()
                && value.asFieldAccessExpr().getScope().asNameExpr().getNameAsString().endsWith("_")) {
            return value.asFieldAccessExpr().getNameAsString();
        }
        return AnnotationValues.text(value, classes).filter(JpaAssociations::validPath).orElse(null);
    }
}
