package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;

/** Не подменяем явный импорт одноимённой аннотацией фреймворка. Фрагменты без импортов допустимы. */
public final class AnnotationOrigin {
    private AnnotationOrigin() {
    }

    public static boolean matches(AnnotationExpr annotation, String expectedPackage) {
        String name = annotation.getName().getIdentifier();
        String expected = expectedPackage + "." + name;
        if (annotation.getName().getQualifier().isPresent()) {
            return annotation.getNameAsString().equals(expected);
        }
        CompilationUnit unit = annotation.findCompilationUnit().orElse(null);
        if (unit == null) {
            return true;
        }
        for (ImportDeclaration imported : unit.getImports()) {
            if (!imported.isAsterisk() && imported.getName().getIdentifier().equals(name)) {
                return expected.equals(imported.getNameAsString());
            }
        }
        return unit.getTypes().stream().noneMatch(type ->
                type.isAnnotationDeclaration() && type.getNameAsString().equals(name));
    }
}
