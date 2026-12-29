package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class AssertedValues {
    private static final String ASSERT_THAT = "assertThat";
    private static final Set<String> OWNERS = Set.of("org.assertj.core.api.Assertions",
            "org.assertj.core.api.AssertionsForClassTypes", "org.assertj.core.api.AssertionsForInterfaceTypes",
            "org.assertj.core.api.BDDAssertions");
    private static final Set<String> DESCRIPTIONS = Set.of("as", "describedAs", "withFailMessage", "overridingErrorMessage");
    private static final Set<String> PRESENT = Set.of("isPresent", "isNotEmpty", "contains", "containsSame",
            "hasValue", "hasValueSatisfying");

    private AssertedValues() {
    }

    public static boolean provesPresent(MethodCallExpr assertion, Expression use) {
        if (!PRESENT.contains(assertion.getNameAsString()) || !(use instanceof NameExpr name)) {
            return false;
        }
        return subject(assertion).filter(NameExpr.class::isInstance)
                .map(NameExpr.class::cast).filter(checked -> sameValue(checked, name)).isPresent();
    }

    public static Optional<Expression> subject(MethodCallExpr assertion) {
        Expression receiver = assertion.getScope().map(Nodes::unwrap).orElse(null);
        while (receiver instanceof MethodCallExpr call && DESCRIPTIONS.contains(call.getNameAsString())) {
            receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        }
        if (receiver instanceof MethodCallExpr start && start.getArguments().size() == 1
                && ASSERT_THAT.equals(start.getNameAsString()) && isStrictAssertion(start)) {
            return Optional.of(Nodes.unwrap(start.getArgument(0)));
        }
        return Optional.empty();
    }

    // Мягкие проверки и одноимённые методы проекта не прерывают выполнение гарантированно.
    private static boolean isStrictAssertion(MethodCallExpr start) {
        if (start.getScope().isPresent()) {
            return OWNERS.stream().anyMatch(owner -> MethodCalls.isStaticCallOn(start, owner));
        }
        if (Types.isDeclaredInProject(start)) {
            return false;
        }
        return start.findCompilationUnit().filter(unit -> {
            List<ImportDeclaration> imports = unit.getImports().stream()
                    .filter(ImportDeclaration::isStatic)
                    .filter(item -> item.isAsterisk() || item.getName().getIdentifier().equals(ASSERT_THAT)).toList();
            if (imports.isEmpty()) {
                return TestClasses.isInside(start) && unit.findFirst(MethodDeclaration.class,
                        method -> method.getNameAsString().equals(ASSERT_THAT)).isEmpty();
            }
            return imports.stream().anyMatch(item -> OWNERS.contains(item.isAsterisk() ? item.getNameAsString()
                    : item.getName().getQualifier().map(Object::toString).orElse("")));
        }).isPresent();
    }

    public static boolean sameValue(NameExpr checked, NameExpr use) {
        if (!checked.getNameAsString().equals(use.getNameAsString())) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(use).orElse(null);
        Node owner = Nodes.enclosingCallable(use).orElse(null);
        if (declared == null || owner == null || LocalTypes.findDeclaration(checked).orElse(null) != declared) {
            return false;
        }
        ReachingDefinitions flow = ReachingDefinitions.forValueReads(owner);
        Set<Node> before = flow.definitionsOf(checked).orElse(Set.of());
        Set<Node> after = flow.definitionsOf(use).orElse(Set.of());
        return !before.isEmpty() && before.size() == after.size() && before.stream()
                .allMatch(definition -> after.stream().anyMatch(other -> other == definition));
    }
}
