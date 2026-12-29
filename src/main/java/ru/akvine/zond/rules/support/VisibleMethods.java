package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;

/** Набор перегрузок до выбора по аргументам. Наследники могут добавить перегрузку или заменить одну из них. */
public final class VisibleMethods {
    private VisibleMethods() {
    }

    public static List<MethodDeclaration> of(TypeDeclaration<?> owner, String name) {
        List<MethodDeclaration> direct = DeclaredMembers.of(owner).methods(name);
        if (owner instanceof ClassOrInterfaceDeclaration type
                && type.getExtendedTypes().isEmpty() && type.getImplementedTypes().isEmpty()) {
            return direct;
        }
        List<MethodDeclaration> visible = null;
        for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
            for (MethodDeclaration candidate : DeclaredMembers.of(parent).methods(name)) {
                if (candidate.isPrivate() || candidate.isStatic() || !MethodSignatures.visibleFrom(candidate, owner)) {
                    continue;
                }
                if (visible == null) {
                    visible = new ArrayList<>(direct);
                }
                merge(visible, candidate, owner);
            }
        }
        return visible == null ? direct : List.copyOf(visible);
    }

    public static void merge(List<MethodDeclaration> methods, MethodDeclaration inherited, TypeDeclaration<?> owner) {
        for (int index = 0; index < methods.size(); index++) {
            MethodDeclaration method = methods.get(index);
            if (!MethodSignatures.overridesIn(method, inherited, owner)) {
                continue;
            }
            if (method.getParentNode().orElse(null) != owner && moreSpecific(inherited, method)) {
                methods.set(index, inherited);
            }
            return;
        }
        methods.add(inherited);
    }

    /** Реализация суперкласса имеет приоритет над default, а дочерний интерфейс может заново объявить метод. */
    public static boolean moreSpecific(MethodDeclaration candidate, MethodDeclaration previous) {
        if (!(previous.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration base)
                || !base.isInterface()
                || !(candidate.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)) {
            return false;
        }
        return !type.isInterface() || ProjectDeclarations.of(type).ancestors(type).stream()
                .anyMatch(ancestor -> ancestor == base);
    }
}
