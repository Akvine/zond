package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.List;
import java.util.Set;

/** Операции, не выполняющие ввод-вывод. Изменение коллекции при этом остаётся побочным эффектом. */
public final class LocalRepositoryOperations {
    private static final Set<String> MAP_METHODS = Set.of(
            "get", "getOrDefault", "containsKey", "put", "putIfAbsent", "remove", "size", "isEmpty");
    private static final Set<String> MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap", "ConcurrentHashMap");

    private LocalRepositoryOperations() {
    }

    public static boolean local(MethodCallExpr call) {
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null) {
            return false;
        }
        if (MAP_METHODS.contains(call.getNameAsString()) && localMap(receiver)) {
            return true;
        }
        return switch (call.getNameAsString()) {
            case "create" -> call.getArguments().size() == 1 && call.getArgument(0).isClassExpr()
                    && (LibraryTypes.isType(receiver, "io.jmix.core.DataManager")
                    || LibraryTypes.isType(receiver, "io.jmix.core.UnconstrainedDataManager"));
            case "requireNonNull" -> MethodCalls.isStaticCallOn(call, "java.util.Objects");
            case "compile" -> MethodCalls.isStaticCallOn(call, "java.util.regex.Pattern");
            case "hasText" -> MethodCalls.isStaticCallOn(call, "org.springframework.util.StringUtils");
            case "isBlank" -> MethodCalls.isStaticCallOn(call, "org.apache.commons.lang.StringUtils")
                    || MethodCalls.isStaticCallOn(call, "org.apache.commons.lang3.StringUtils");
            default -> false;
        };
    }

    private static boolean localMap(Expression receiver) {
        if (!(LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator field)
                || !(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || !declaration.isFinal() || !(declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        if (field.getInitializer().isPresent()) {
            return createsMap(field.getInitializer().get());
        }
        List<ConstructorDeclaration> constructors = owner.getConstructors();
        if (constructors.isEmpty()) {
            return false;
        }
        for (ConstructorDeclaration constructor : constructors) {
            List<AssignExpr> assignments = constructor.getBody().findAll(AssignExpr.class,
                    assign -> LocalTypes.findDeclaration(assign.getTarget()).orElse(null) == field);
            if (assignments.size() != 1 || !createsMap(assignments.getFirst().getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean createsMap(Expression value) {
        if (value instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()) {
            String type = creation.getType().getNameAsString();
            String prefix = type.equals("ConcurrentHashMap") ? "java.util.concurrent." : "java.util.";
            return MAPS.contains(type) && LibraryTypes.isType(creation.getType(), prefix + type);
        }
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("collect")
                && call.getArguments().size() == 1 && call.getArgument(0) instanceof MethodCallExpr collector
                && collector.getNameAsString().equals("toMap") && collector.getArguments().size() <= 3
                && MethodCalls.isStaticCallOn(collector, "java.util.stream.Collectors")
                && call.getScope().filter(IterationBounds::isStream).isPresent();
    }
}
