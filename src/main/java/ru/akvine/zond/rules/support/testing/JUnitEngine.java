package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;

import java.util.Set;

/** Различия контрактов JUnit 4 и Jupiter определяем по аннотации метода и её происхождению. */
public enum JUnitEngine {
    LEGACY, JUPITER, UNKNOWN, OTHER;

    private static final Set<String> TESTS =
            Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate");

    public static JUnitEngine test(MethodDeclaration method) {
        return Annotations.findEffective(method, TESTS).map(JUnitEngine::of).orElse(OTHER);
    }

    public static JUnitEngine of(AnnotationExpr tag) {
        String name = tag.getName().getIdentifier();
        if (belongs(tag, "org.junit." + name)
                || name.equals("RunWith") && belongs(tag, "org.junit.runner.RunWith")) {
            return LEGACY;
        }
        if (belongs(tag, "org.junit.jupiter.api." + name) || belongs(tag, "org.junit.jupiter.params." + name)
                || belongs(tag, "org.junit.jupiter.params.provider." + name)
                || name.equals("ExtendWith") && belongs(tag, "org.junit.jupiter.api.extension.ExtendWith")) {
            return JUPITER;
        }
        if (tag.getName().getQualifier().isPresent() || ProjectDeclarations.of(tag).find(name, tag).isPresent()
                || tag.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream()).anyMatch(item ->
                item.isAsterisk() ? item.getNameAsString().equals("org.testng.annotations")
                        : item.getName().getIdentifier().equals(name))) {
            return OTHER;
        }
        return UNKNOWN;
    }

    private static boolean belongs(AnnotationExpr tag, String qualified) {
        return tag.getName().getQualifier().isPresent() ? tag.getNameAsString().equals(qualified)
                : LibraryTypes.imported(tag, qualified, tag.getName().getIdentifier());
    }

    public static boolean customRunner(TypeDeclaration<?> owner) {
        return Annotations.has(owner, "RunWith") || ProjectDeclarations.of(owner).ancestors(owner).stream()
                .anyMatch(parent -> Annotations.has(parent, "RunWith"));
    }

    public String invalidTest(MethodDeclaration method, TypeDeclaration<?> owner) {
        if (this == OTHER || this == LEGACY && customRunner(owner)) {
            return null;
        }
        if (method.isPrivate() || method.isStatic()) {
            return "объявлен как " + (method.isPrivate() ? "private" : "static")
                    + ". JUnit ожидает доступный метод экземпляра";
        }
        if (this == LEGACY && (!method.isPublic() || !method.getParameters().isEmpty())) {
            return "нарушает контракт JUnit 4. Объявите public void без аргументов";
        }
        if (this != UNKNOWN && !method.getType().isVoidType() && !Annotations.has(method, "TestFactory")) {
            return "возвращает значение. Укажите void и проверьте результат внутри теста";
        }
        return null;
    }
}
