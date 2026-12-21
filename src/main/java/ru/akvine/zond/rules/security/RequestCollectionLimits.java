package ru.akvine.zond.rules.security;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.PropertyAccess;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Находит программные проверки размера после привязки запроса. Обратный обход от отказа
 * к параметру обработчика сохраняет соответствие аргументов даже у общих валидаторов.
 * Один достижимый отказ ещё не доказывает ограничение на каждом пути.
 */
public final class RequestCollectionLimits {
    private static final int MAX_STEPS = 8;
    private static final Set<String> MAX = Set.of("max");
    private final ProjectClasses classes;
    private final CallGraph.Incoming graph;
    private final Predicate<MethodDeclaration> handler;
    private final Map<Parameter, Map<String, Integer>> visited = new IdentityHashMap<>();
    private final Set<VariableDeclarator> checked = Collections.newSetFromMap(new IdentityHashMap<>());

    private RequestCollectionLimits(List<SourceFile> files, ProjectClasses classes,
                                    Predicate<MethodDeclaration> handler) {
        this.classes = classes;
        this.graph = CallGraph.incoming(files);
        this.handler = handler;
    }

    public static Set<VariableDeclarator> checks(List<SourceFile> files, ProjectClasses classes,
                                                 Predicate<MethodDeclaration> handler) {
        RequestCollectionLimits limits = new RequestCollectionLimits(files, classes, handler);
        for (SourceFile file : files) {
            for (IfStmt branch : file.nodesOf(IfStmt.class)) {
                if (rejects(branch.getThenStmt())) {
                    limits.inspect(Nodes.unwrap(branch.getCondition()));
                }
            }
        }
        return limits.checked;
    }

    public static boolean annotated(ClassOrInterfaceDeclaration type, FieldDeclaration field, VariableDeclarator member) {
        if (hasMaximum(field.getAnnotations()) || hasMaximum(member.getType().getAnnotations())) {
            return true;
        }
        String name = member.getNameAsString();
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        return type.getMethodsByName(getter).stream()
                .filter(method -> !method.isStatic() && method.getParameters().isEmpty())
                .anyMatch(method -> hasMaximum(method.getAnnotations())
                        || hasMaximum(method.getType().getAnnotations()));
    }

    private static boolean hasMaximum(List<AnnotationExpr> annotations) {
        return annotations.stream().filter(annotation -> annotation.getName().getIdentifier().equals("Size"))
                .flatMap(annotation -> AnnotationValues.expressions(annotation, MAX).stream())
                .anyMatch(RequestCollectionLimits::finite);
    }

    private static boolean finite(Expression value) {
        Long n = ConstantOperations.number(value);
        if (n != null) {
            return n >= 0 && n < Integer.MAX_VALUE;
        }
        String text = Nodes.unwrap(value).toString();
        return !text.equals("MAX_VALUE") && !text.endsWith(".MAX_VALUE");
    }

    private static boolean rejects(Statement statement) {
        if (statement.isThrowStmt()) {
            return true;
        }
        return statement.isBlockStmt() && statement.asBlockStmt().getStatements().getLast()
                .filter(Statement::isThrowStmt).isPresent();
    }

    private void inspect(Expression condition) {
        if (!(condition instanceof BinaryExpr comparison)) {
            return;
        }
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        switch (comparison.getOperator()) {
            case AND, OR -> {
                inspect(left);
                inspect(right);
            }
            case GREATER, GREATER_EQUALS -> checkSize(left, right);
            case LESS, LESS_EQUALS -> checkSize(right, left);
            default -> {
                // Проверка минимума либо условие без границы.
            }
        }
    }

    private void checkSize(Expression size, Expression max) {
        if (size instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getArguments().isEmpty() && isLimit(max)) {
            call.getScope().ifPresent(receiver -> trace(receiver, null, MAX_STEPS));
        }
    }

    private boolean isLimit(Expression value) {
        if (ConstantOperations.number(value) != null) {
            return finite(value);
        }
        if (value instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if (!(method.startsWith("getMax") || method.endsWith("Count") || method.endsWith("Limit"))) {
                return false;
            }
            return call.getScope().flatMap(LocalTypes::typeOf)
                    .filter(type -> type.contains("Propert") || type.contains("Config") || type.contains("Settings"))
                    .isPresent();
        }
        return LocalTypes.findDeclaration(value).filter(VariableDeclarator.class::isInstance)
                .flatMap(declaration -> declaration.getParentNode().filter(FieldDeclaration.class::isInstance))
                .map(FieldDeclaration.class::cast).filter(field -> Annotations.has(field, "Value")).isPresent();
    }

    private void trace(Expression expression, String property, int remaining) {
        if (remaining <= 0) {
            return;
        }
        Expression value = Nodes.unwrap(expression);
        if (property == null && value instanceof MethodCallExpr getter && getter.getScope().isPresent()) {
            PropertyAccess.readProperty(getter)
                    .ifPresent(name -> trace(getter.getScope().get(), name, remaining - 1));
            return;
        }
        if (LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && !ConstantValues.isReassigned(parameter)) {
            traceArgument(method, parameter, property, remaining - 1);
            return;
        }
        LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                .ifPresent(alias -> trace(alias, property, remaining - 1));
    }

    private void traceArgument(MethodDeclaration method, Parameter parameter, String property, int remaining) {
        Map<String, Integer> depths = visited.computeIfAbsent(parameter, key -> new HashMap<>());
        if (depths.getOrDefault(property, -1) >= remaining) {
            return;
        }
        depths.put(property, remaining);
        if (property != null && handler.test(method)
                && parameter.getType().isClassOrInterfaceType()) {
            classes.resolve(parameter.getType().asClassOrInterfaceType())
                    .flatMap(type -> type.getFieldByName(property)).stream()
                    .flatMap(field -> field.getVariables().stream())
                    .filter(member -> member.getNameAsString().equals(property))
                    .forEach(checked::add);
            return;
        }
        int index = method.getParameters().indexOf(parameter);
        for (CallGraph.Call call : graph.uniqueCallsTo(method)) {
            if (index >= 0 && index < call.site().getArguments().size()) {
                trace(call.site().getArgument(index), property, remaining);
            }
        }
    }
}
