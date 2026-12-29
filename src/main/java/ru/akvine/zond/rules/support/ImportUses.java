package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Индекс сохраняет только неиспользуемые импорты. Временные таблицы имён освобождаются сразу после обхода. */
public final class ImportUses {
    private static final SourceIndexes.Key<List<ImportDeclaration>> KEY = new SourceIndexes.Key<>();

    private ImportUses() {
    }

    public static List<ImportDeclaration> unused(SourceFile source) {
        if (source.unit().getImports().isEmpty()) {
            return List.of();
        }
        return source.indexed(KEY, ImportUses::findUnused);
    }

    public static List<ImportDeclaration> findUnused(SourceFile source) {
        Set<String> missing = new HashSet<>();
        Set<String> statics = new HashSet<>();
        for (ImportDeclaration item : source.unit().getImports()) {
            if (!item.isAsterisk()) {
                String name = item.getName().getIdentifier();
                missing.add(name);
                if (item.isStatic()) {
                    statics.add(name);
                }
            }
        }
        if (missing.isEmpty()) {
            return List.of();
        }
        ImportScopes scopes = new ImportScopes(source, missing);
        for (ClassOrInterfaceType type : source.nodesOf(ClassOrInterfaceType.class)) {
            String name = type.getNameAsString();
            if (type.getScope().isEmpty() && missing.contains(name) && !scopes.hidesType(type, name)) {
                missing.remove(name);
            }
        }
        for (Name name : source.nodesOf(Name.class)) {
            Node parent = name.getParentNode().orElse(null);
            if (parent instanceof AnnotationExpr || parent instanceof ModuleUsesDirective
                    || parent instanceof ModuleProvidesDirective) {
                String first = firstPart(name);
                if (missing.contains(first) && !scopes.hidesType(name, first)) {
                    missing.remove(first);
                }
            }
        }
        if (!statics.isEmpty()) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                String name = call.getNameAsString();
                if (call.getScope().isEmpty() && statics.contains(name) && missing.contains(name)
                        && !ImportScopes.hidesMethod(call)) {
                    missing.remove(name);
                }
            }
        }
        for (NameExpr use : source.nodesOf(NameExpr.class)) {
            String name = use.getNameAsString();
            if (!missing.contains(name) || ImportScopes.hidesValue(use)) {
                continue;
            }
            if (statics.contains(name) && !ImportScopes.enumLabel(use)
                    || qualifier(use) && !scopes.hidesType(use, name)) {
                missing.remove(name);
            }
        }
        if (missing.isEmpty()) {
            return List.of();
        }
        source.unit().getAllComments().forEach(comment -> DocumentationImports.collect(comment, missing));
        List<ImportDeclaration> result = new ArrayList<>();
        for (ImportDeclaration item : source.unit().getImports()) {
            if (!item.isAsterisk() && missing.contains(item.getName().getIdentifier())) {
                result.add(item);
            }
        }
        return List.copyOf(result);
    }

    public static boolean qualifier(NameExpr use) {
        Node parent = use.getParentNode().orElse(null);
        return parent instanceof FieldAccessExpr access && access.getScope() == use
                || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == use
                || parent instanceof MethodReferenceExpr reference && reference.getScope() == use;
    }

    public static String firstPart(Name name) {
        Name first = name;
        while (first.getQualifier().isPresent()) {
            first = first.getQualifier().orElseThrow();
        }
        return first.getIdentifier();
    }
}
