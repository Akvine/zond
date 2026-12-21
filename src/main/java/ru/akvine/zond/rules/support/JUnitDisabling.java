package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;

import java.util.Set;

/** Отличает отключение теста от аннотации другого тестового движка. */
public final class JUnitDisabling {
    private static final String JUPITER = "org.junit.jupiter.api.";
    private static final String VINTAGE = "org.junit.";
    private static final Set<String> TESTS =
            Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestTemplate", "TestFactory");
    private static final Set<String> DISABLE = Set.of("Ignore", "Disabled");

    private JUnitDisabling() {
    }

    public static boolean applicable(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        return DISABLE.contains(name)
                && AnnotationOrigin.matches(annotation, name.equals("Disabled") ? "org.junit.jupiter.api" : "org.junit");
    }

    public static boolean differentEngine(AnnotationExpr annotation) {
        if (!(annotation.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
            return false;
        }
        AnnotationExpr test = Annotations.find(method, TESTS).orElse(null);
        if (test == null) {
            return false;
        }
        if (annotation.getName().getIdentifier().equals("Disabled")) {
            return qualified(test, VINTAGE + "Test");
        }
        boolean jupiter = qualified(test, JUPITER + test.getName().getIdentifier())
                || qualified(test, "org.junit.jupiter.params.ParameterizedTest");
        return jupiter && !migrationSupport(method);
    }

    public static boolean disabled(MethodDeclaration method) {
        return method.getAnnotations().stream().filter(JUnitDisabling::applicable)
                .anyMatch(annotation -> !differentEngine(annotation));
    }

    public static boolean missingTest(AnnotationExpr annotation) {
        if (!(annotation.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !method.getAnnotations().stream().allMatch(JUnitDisabling::applicable)
                || !method.getNameAsString().startsWith("test")) {
            return false;
        }
        return method.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(owner -> owner.getMethods().stream().anyMatch(TestClasses::isTestMethod)).isPresent();
    }

    private static boolean migrationSupport(MethodDeclaration method) {
        ClassOrInterfaceDeclaration owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        return Annotations.findEffective(owner, Set.of("EnableJUnit4MigrationSupport")).isPresent()
                || Annotations.find(owner, "ExtendWith").stream()
                .flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of("value")).stream())
                .anyMatch(value -> value.isClassExpr() && value.asClassExpr().getTypeAsString().endsWith("IgnoreCondition"));
    }

    private static boolean qualified(AnnotationExpr annotation, String expected) {
        if (annotation.getName().getQualifier().isPresent()) {
            return annotation.getNameAsString().equals(expected);
        }
        return expected.endsWith("." + annotation.getNameAsString())
                && annotation.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isStatic() && !item.isAsterisk() && item.getNameAsString().equals(expected));
    }
}
