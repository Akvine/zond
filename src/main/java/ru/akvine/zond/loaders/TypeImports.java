package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.ImportDeclaration;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Видимые типы одного файла. Сохраняет порядок импортов для последовательного разрешения имён. */
public record TypeImports(String packageName, Set<String> explicit, Set<String> wildcards) {
    private static final DataKey<TypeImports> KEY = new DataKey<>() {};

    public TypeImports {
        explicit = orderedCopy(explicit);
        wildcards = orderedCopy(wildcards);
    }

    public static Set<String> orderedCopy(Set<String> names) {
        if (names.size() < 2) {
            return Set.copyOf(names);
        }
        return Collections.unmodifiableSet(new LinkedHashSet<>(names));
    }

    /** Индекс создаётся до запуска правил и принадлежит только текущему дереву. */
    public static void install(CompilationUnit unit) {
        unit.setData(KEY, read(unit));
        StaticMemberImports.install(unit);
    }

    public static TypeImports of(CompilationUnit unit) {
        return unit.containsData(KEY) ? unit.getData(KEY) : read(unit);
    }

    public static TypeImports read(CompilationUnit unit) {
        String owner = unit.getPackageDeclaration().map(declaration -> declaration.getNameAsString()).orElse("");
        Set<String> explicit = new LinkedHashSet<>();
        Set<String> wildcards = new LinkedHashSet<>();
        for (ImportDeclaration declaration : unit.getImports()) {
            if (declaration.isStatic()) {
                continue;
            }
            if (declaration.isAsterisk()) {
                wildcards.add(declaration.getNameAsString());
            } else {
                explicit.add(declaration.getNameAsString());
            }
        }
        return new TypeImports(owner, explicit, wildcards);
    }
}
