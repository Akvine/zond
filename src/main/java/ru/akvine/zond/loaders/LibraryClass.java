package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.Context;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeParameterDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistClassDeclaration;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import javassist.CtClass;
import javassist.CtMethod;
import ru.akvine.zond.rules.support.CallParameterTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JavaParser повторяет выбор перегрузки при выводе типа каждого следующего звена цепочки.
 * Запоминаем только само объявление из JAR, в пределах класса одного решателя.
 * Подстановка аргументов типа и проверка контекста присваивания остаются у JavaParser.
 */
public final class LibraryClass extends JavassistClassDeclaration {
    private static final int CAPACITY = 768;

    private final Map<Signature, SymbolReference<ResolvedMethodDeclaration>> lookup = new ConcurrentHashMap<>(2);
    private final CtClass declaration;
    private final TypeSolver module;
    private volatile Map<String, List<CtMethod>> groups;
    private final Map<String, List<ResolvedMethodDeclaration>> families = new ConcurrentHashMap<>(2);
    private volatile List<ResolvedTypeParameterDeclaration> parameters;
    private volatile List<ResolvedReferenceType> parents;

    public LibraryClass(CtClass declaration, TypeSolver module) {
        super(declaration, module);
        this.declaration = declaration;
        this.module = module;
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

    @Override
    public SymbolReference<ResolvedMethodDeclaration> solveMethod(String name, List<ResolvedType> arguments,
                                                                 boolean staticOnly) {
        Signature key = Signature.of(name, arguments, staticOnly);
        if (key == null) {
            return select(name, arguments, staticOnly);
        }
        SymbolReference<ResolvedMethodDeclaration> known = lookup.get(key);
        if (known != null) {
            return known;
        }
        // Вложенное разрешение может повторно обратиться к тому же классу.
        SymbolReference<ResolvedMethodDeclaration> selected = select(name, arguments, staticOnly);
        if (selected.isSolved() && lookup.size() < CAPACITY
                && selected.getCorrespondingDeclaration() instanceof JavassistMethodDeclaration) {
            lookup.putIfAbsent(key, selected);
        }
        return selected;
    }

    private List<ResolvedMethodDeclaration> family(String name, List<ResolvedType> arguments) {
        if (arguments.isEmpty()) {
            return null;
        }
        Map<String, List<CtMethod>> known = groups;
        if (known == null) {
            known = LibraryMethods.groups(declaration);
            groups = known;
        }
        List<CtMethod> methods = known.get(name);
        if (methods == null) {
            return null;
        }
        List<ResolvedMethodDeclaration> declared = families.computeIfAbsent(name, ignored -> methods.stream()
                .<ResolvedMethodDeclaration>map(method -> new LibraryMethods.Method(method, module)).toList());
        return LibraryMethods.candidates(declared, arguments);
    }

    private SymbolReference<ResolvedMethodDeclaration> select(String name, List<ResolvedType> arguments,
                                                              boolean staticOnly) {
        List<ResolvedMethodDeclaration> group = family(name, arguments);
        return group == null ? super.solveMethod(name, arguments, staticOnly)
                : LibraryMethods.select(this, module, name, arguments, staticOnly, group);
    }

    @Override
    public Optional<MethodUsage> solveMethodAsUsage(String name, List<ResolvedType> arguments,
                                                   Context context, List<ResolvedType> parameters) {
        List<ResolvedMethodDeclaration> group = family(name, arguments);
        if (group == null || !parameters.isEmpty() || !getTypeParameters().isEmpty()) {
            return super.solveMethodAsUsage(name, arguments, context, parameters);
        }
        return LibraryMethods.bind(this, module, name, arguments, context, group);
    }

    public record Signature(String method, String first, String second, boolean staticOnly) {
        public static Signature of(String method, List<ResolvedType> types, boolean staticOnly) {
            if (types.size() > 2) {
                return null;
            }
            try {
                String first = types.isEmpty() ? "" : CallParameterTypes.concrete(types.getFirst(), 0, types.size() == 1);
                String second = types.size() < 2 ? "" : CallParameterTypes.concrete(types.get(1), 0);
                return first == null || second == null ? null : new Signature(method, first, second, staticOnly);
            } catch (RuntimeException | StackOverflowError unresolved) {
                // Частичная сигнатура не пригодна для повторного использования.
                return null;
            }
        }
    }
}
