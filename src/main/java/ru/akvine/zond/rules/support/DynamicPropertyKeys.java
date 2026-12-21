package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.files.ConfigKeys;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Ключ вида PREFIX + tenant + ".timeout". Неизвестной части сопоставляется ровно один сегмент. */
public record DynamicPropertyKeys(String prefix, String suffix) {
    private static final Set<String> SOURCES = Set.of("Environment", "ConfigurableEnvironment", "StandardEnvironment",
            "StandardServletEnvironment", "ConfigurableWebEnvironment", "PropertyResolver", "ConfigurablePropertyResolver",
            "Properties", "PropertySource", "MapPropertySource");
    private static final int MAX_PARTS = 12;

    public boolean matches(String key) {
        if (!key.startsWith(prefix) || !key.endsWith(suffix)) {
            return false;
        }
        int end = key.length() - suffix.length();
        int separator = key.indexOf('.', prefix.length());
        return end > prefix.length() && (separator == -1 || separator >= end);
    }

    public static Optional<DynamicPropertyKeys> read(MethodCallExpr call, ProjectClasses classes) {
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        int index = source(call) ? 0 : delegatedKey(call, classes);
        if (index < 0 || index >= call.getArguments().size()) {
            return Optional.empty();
        }
        Expression key = Nodes.unwrap(call.getArgument(index));
        if (key.isNameExpr() && LocalTypes.findDeclaration(key).orElse(null) instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                && !ConstantValues.isReassigned(local)) {
            key = local.getInitializer().map(Nodes::unwrap).orElse(key);
        }
        List<Expression> parts = new ArrayList<>();
        if (!split(key, parts, MAX_PARTS) || parts.size() < 2) {
            return Optional.empty();
        }
        StringBuilder prefix = new StringBuilder();
        StringBuilder suffix = new StringBuilder();
        boolean hole = false;
        for (Expression part : parts) {
            Optional<String> value = ConstantValues.evaluate(part).filter(String.class::isInstance)
                    .map(String.class::cast).or(() -> AnnotationValues.text(part, classes));
            if (value.isPresent()) {
                (hole ? suffix : prefix).append(ConfigKeys.normalize(value.get()));
            } else if (hole) {
                return Optional.empty();
            } else {
                hole = true;
            }
        }
        if (!hole || !prefix.toString().endsWith(".") || !suffix.isEmpty() && suffix.charAt(0) != '.') {
            return Optional.empty();
        }
        return Optional.of(new DynamicPropertyKeys(prefix.toString(), suffix.toString()));
    }

    private static boolean source(MethodCallExpr call) {
        return call.getScope().flatMap(LocalTypes::typeOf).filter(SOURCES::contains).isPresent()
                && !Types.isDeclaredInProject(call);
    }

    private static int delegatedKey(MethodCallExpr call, ProjectClasses classes) {
        MethodDeclaration method = call.getScope().flatMap(LibraryTypes::declared)
                .flatMap(type -> type.toClassOrInterfaceType()).flatMap(classes::resolve)
                .flatMap(owner -> MethodCalls.findCallee(call, owner)).orElse(null);
        if (method == null) {
            return -1;
        }
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(exit, method)
                    || !(exit.getExpression().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr get)
                    || !get.getNameAsString().equals(call.getNameAsString()) || get.getArguments().isEmpty()
                    || !source(get)) {
                continue;
            }
            if (LocalTypes.findDeclaration(get.getArgument(0)).orElse(null) instanceof Parameter param
                    && !ConstantValues.isReassigned(param)) {
                return method.getParameters().indexOf(param);
            }
        }
        return -1;
    }

    private static boolean split(Expression expression, List<Expression> parts, int depth) {
        if (depth <= 0 || parts.size() >= MAX_PARTS) {
            return false;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return split(binary.getLeft(), parts, depth - 1) && split(binary.getRight(), parts, depth - 1);
        }
        parts.add(value);
        return true;
    }
}
