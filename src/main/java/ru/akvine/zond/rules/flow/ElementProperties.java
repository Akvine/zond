package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Lombok;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Проверяет обращения к свойствам элемента, чтобы не переносить результат произвольного вызова. */
public final class ElementProperties {
    private static final int MAX_CHAIN = 10;
    private final FilteredElements selection;
    private final Set<String> reads = new HashSet<>();

    public ElementProperties(FilteredElements selection) {
        this.selection = selection;
    }

    public boolean stable() {
        if (!pure(selection.filter()) || selection.comparator() != null && !pure(selection.comparator())) {
            return false;
        }
        // Сохраниться должны именно две альтернативы, которые проверят ещё раз после выборки.
        reads.clear();
        for (MethodCallExpr call : selection.predicate().findAll(MethodCallExpr.class)) {
            if (read(call, selection.filter().getParameters(), 0) == null) {
                return false;
            }
        }
        return true;
    }

    private boolean pure(LambdaExpr lambda) {
        if (lambda.getBody().findFirst(AssignExpr.class).isPresent()
                || lambda.getBody().findFirst(ObjectCreationExpr.class).isPresent()
                || lambda.getBody().findFirst(LambdaExpr.class).isPresent()
                || lambda.getBody().findFirst(UnaryExpr.class, unary -> switch (unary.getOperator()) {
                    case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                    default -> false;
                }).isPresent()) {
            return false;
        }
        for (MethodCallExpr call : lambda.getBody().findAll(MethodCallExpr.class)) {
            if (read(call, lambda.getParameters(), 0) == null) {
                return false;
            }
        }
        return true;
    }

    private VariableDeclarator read(MethodCallExpr call, List<Parameter> roots, int depth) {
        String name = call.getNameAsString();
        String property = property(name, name.startsWith("is") ? "is" : "get");
        if (depth > MAX_CHAIN || !call.getArguments().isEmpty() || call.getScope().isEmpty() || property.isEmpty()) {
            return null;
        }
        ClassOrInterfaceDeclaration type = receiver(call.getScope().get(), roots, depth);
        if (type == null || !DirectProperties.directGetter(type, property, name)) {
            return null;
        }
        FieldDeclaration field = type.getFieldByName(property).orElse(null);
        if (field == null || field.isVolatile() || field.isStatic()) {
            return null;
        }
        reads.add(property);
        return field.getVariables().stream().filter(variable -> variable.getNameAsString().equals(property))
                .findFirst().orElse(null);
    }

    private ClassOrInterfaceDeclaration receiver(Expression expression, List<Parameter> roots, int depth) {
        if (expression.isNameExpr()) {
            Node target = LocalTypes.findDeclaration(expression).orElse(null);
            if (roots.isEmpty() ? target == selection.element() : roots.stream().anyMatch(parameter -> parameter == target)) {
                return selection.type();
            }
        } else if (expression instanceof MethodCallExpr call) {
            VariableDeclarator field = read(call, roots, depth + 1);
            if (field != null && ProjectDeclarations.of(field).find(field.getType().asString(), field)
                    .orElse(null) instanceof ClassOrInterfaceDeclaration type) {
                return type;
            }
        }
        return null;
    }

    public boolean independentWrite(MethodCallExpr call) {
        String property = property(call.getNameAsString(), "set");
        if (property.isEmpty() || reads.contains(property) || call.getScope().isEmpty()
                || call.getArguments().size() != 1 || !call.getArgument(0).isLiteralExpr()) {
            return false;
        }
        ClassOrInterfaceDeclaration owner = receiver(call.getScope().get(), List.of(), 0);
        if (owner == null || !owner.getMethodsByName(call.getNameAsString()).isEmpty()) {
            return false;
        }
        return owner.getFieldByName(property).filter(field -> Lombok.hasSetter(owner, field)).isPresent();
    }

    private String property(String method, String prefix) {
        if (!method.startsWith(prefix) || method.length() <= prefix.length()) {
            return "";
        }
        return Character.toLowerCase(method.charAt(prefix.length())) + method.substring(prefix.length() + 1);
    }
}
