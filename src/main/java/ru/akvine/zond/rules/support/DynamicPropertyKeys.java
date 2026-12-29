package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.binding.PropertyKeyExpression;
import ru.akvine.zond.rules.support.binding.PropertyKeyPattern;

import java.util.NavigableSet;
import java.util.function.Consumer;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Чтение одного из допустимых вариантов полного ключа, без поиска подстрок. */
public record DynamicPropertyKeys(List<PropertyKeyPattern> variants) {
    private static final Set<String> SOURCES = Set.of("Environment", "ConfigurableEnvironment", "StandardEnvironment",
            "StandardServletEnvironment", "ConfigurableWebEnvironment", "PropertyResolver", "ConfigurablePropertyResolver",
            "Properties", "PropertySource", "MapPropertySource");

    public boolean matches(String key) {
        return variants.stream().anyMatch(pattern -> pattern.matches(key));
    }

    /** Перебираем только ключи с подходящим началом. Обычно это несколько строк профиля. */
    public void matchCandidates(NavigableSet<String> candidates, Consumer<String> found) {
        for (PropertyKeyPattern variant : variants) {
            String prefix = variant.prefix();
            if (variant.parts().size() == 1) {
                if (candidates.contains(prefix)) {
                    found.accept(prefix);
                }
                continue;
            }
            for (String key : candidates.tailSet(prefix, true)) {
                if (!key.startsWith(prefix)) {
                    break;
                }
                if (variant.matches(key)) {
                    found.accept(key);
                }
            }
        }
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
        List<PropertyKeyPattern> variants = new PropertyKeyExpression(classes).patterns(key);
        return variants.isEmpty() ? Optional.empty() : Optional.of(new DynamicPropertyKeys(variants));
    }

    public static boolean springEnvironment(MethodCallExpr call) {
        return call.getScope().flatMap(LocalTypes::typeOf)
                .filter(name -> !name.equals("Properties") && !name.endsWith("PropertySource")).isPresent();
    }

    public static boolean source(MethodCallExpr call) {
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
}
