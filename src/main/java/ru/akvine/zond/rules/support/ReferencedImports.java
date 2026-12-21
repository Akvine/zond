package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;

import java.util.HashSet;
import java.util.Set;

/** Имена из тела программы. Комментарии, строковые литералы и сами импорты не создают рёбер графа. */
public final class ReferencedImports {
    private final Set<String> types = new HashSet<>();
    private final Set<String> staticMembers = new HashSet<>();
    private final Set<String> explicit = new HashSet<>();

    public ReferencedImports(SourceFile source) {
        for (ClassOrInterfaceType type : source.nodesOf(ClassOrInterfaceType.class)) {
            if (type.getScope().isEmpty()) {
                types.add(type.getNameAsString());
            }
        }
        for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
            String name = annotation.getNameAsString();
            int dot = name.indexOf('.');
            types.add(dot < 0 ? name : name.substring(0, dot));
        }
        for (NameExpr name : source.nodesOf(NameExpr.class)) {
            // Константа из static-импорта либо получатель статического вызова.
            staticMembers.add(name.getNameAsString());
            types.add(name.getNameAsString());
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (call.getScope().isEmpty()) {
                staticMembers.add(call.getNameAsString());
            }
        }
        for (ImportDeclaration item : source.unit().getImports()) {
            if (!item.isAsterisk() && !item.isStatic()) {
                explicit.add(item.getName().getIdentifier());
            }
        }
        source.unit().getTypes().stream().map(TypeDeclaration::getNameAsString).forEach(explicit::add);
    }

    public boolean used(ImportDeclaration item, Set<String> packageTypes) {
        if (item.isAsterisk()) {
            // Статический импорт может получить и унаследованный член из зависимости.
            return item.isStatic() || packageTypes.stream().anyMatch(type -> types.contains(type) && !explicit.contains(type));
        }
        String name = item.getName().getIdentifier();
        return types.contains(name) || item.isStatic() && staticMembers.contains(name);
    }
}
