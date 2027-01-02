package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeParameterDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistInterfaceDeclaration;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import javassist.CtClass;
import javassist.CtMethod;
import javassist.bytecode.AccessFlag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * JavaParser 3.27 при перечислении методов интерфейса включает сгенерированные javac мосты.
 * Тогда при выборе между List&lt;T&gt; и Iterable у одной сигнатуры результат зависит от порядка
 * обхода множества. Применяем тот же фильтр, что и при разрешении прямых вызовов в JavaParser.
 */
public final class LibraryInterface extends JavassistInterfaceDeclaration {
    private final CtClass declaration;
    private final TypeSolver module;
    private volatile List<ResolvedTypeParameterDeclaration> parameters;
    private volatile List<ResolvedReferenceType> parents;

    public LibraryInterface(CtClass declaration, TypeSolver module) {
        super(declaration, module);
        this.declaration = declaration;
        this.module = module;
    }

    @Override
    public Set<ResolvedMethodDeclaration> getDeclaredMethods() {
        Set<ResolvedMethodDeclaration> methods = new LinkedHashSet<>();
        for (CtMethod method : declaration.getDeclaredMethods()) {
            int flags = method.getMethodInfo2().getAccessFlags();
            if ((flags & (AccessFlag.BRIDGE | AccessFlag.SYNTHETIC)) == 0) {
                methods.add(new JavassistMethodDeclaration(method, module));
            }
        }
        return methods;
    }

    /** Только непосредственные родители из неизменяемой сигнатуры. Подстановка T у экземпляра выполняется отдельно. */
    @Override
    public List<ResolvedReferenceType> getAncestors(boolean acceptIncompleteList) {
        List<ResolvedReferenceType> known = parents;
        if (known == null) {
            if (acceptIncompleteList) {
                return super.getAncestors(true);
            }
            known = List.copyOf(super.getAncestors(false));
            parents = known;
        }
        // Некоторые клиенты JavaParser меняют возвращённый список.
        return new ArrayList<>(known);
    }

    @Override
    public List<ResolvedTypeParameterDeclaration> getTypeParameters() {
        List<ResolvedTypeParameterDeclaration> known = parameters;
        if (known == null) {
            known = List.copyOf(super.getTypeParameters());
            parameters = known;
        }
        return known;
    }
}
