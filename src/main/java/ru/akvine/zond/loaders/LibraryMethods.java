package ru.akvine.zond.loaders;

import com.github.javaparser.resolution.Context;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedParameterDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeParameterDeclaration;
import com.github.javaparser.resolution.logic.MethodResolutionLogic;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.javaparsermodel.contexts.ContextHelper;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import javassist.CtClass;
import javassist.CtMethod;
import javassist.Modifier;
import javassist.bytecode.AccessFlag;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Сигнатуры статических перегрузок зависят от модуля, подстановка типов зависит от вызова. */
public final class LibraryMethods {
    private static final int MIN_GROUP = 8;
    private static final int MAX_GROUP = 512;
    private static final int MAX_ANCESTORS = 128;

    private LibraryMethods() {
    }

    public static Map<String, List<CtMethod>> groups(CtClass owner) {
        CtMethod[] methods = owner.getDeclaredMethods();
        if (methods.length < MIN_GROUP) {
            return Map.of();
        }
        Map<String, List<CtMethod>> groups = new HashMap<>();
        for (CtMethod method : methods) {
            groups.computeIfAbsent(method.getName(), ignored -> new ArrayList<>(1)).add(method);
        }
        groups.values().removeIf(group -> group.size() < MIN_GROUP || group.size() > MAX_GROUP
                || group.stream().anyMatch(method -> !eligible(method)));
        return Map.copyOf(groups);
    }

    private static boolean eligible(CtMethod method) {
        int flags = method.getMethodInfo2().getAccessFlags();
        return Modifier.isStatic(flags) && (flags & (AccessFlag.SYNTHETIC | AccessFlag.BRIDGE)) == 0
                && method.getMethodInfo2().getAttribute("Synthetic") == null;
    }

    /** Проверяем необходимое условие применимости по стиранию параметра. Все подстановки остаются у решателя. */
    public static List<ResolvedMethodDeclaration> candidates(List<ResolvedMethodDeclaration> methods,
                                                              List<ResolvedType> arguments) {
        if (arguments.size() != 1 || !arguments.getFirst().isReferenceType()) {
            return methods;
        }
        ResolvedReferenceType argument = arguments.getFirst().asReferenceType();
        try {
            Set<String> names = hierarchy(argument);
            if (names.isEmpty()) {
                return methods;
            }
            List<ResolvedMethodDeclaration> subset = new ArrayList<>();
            for (ResolvedMethodDeclaration candidate : methods) {
                if (!(candidate instanceof Method compiled) || compiled.accepts(names)) {
                    subset.add(candidate);
                }
            }
            return subset;
        } catch (RuntimeException | StackOverflowError unavailable) {
            return methods;
        }
    }

    private static Set<String> hierarchy(ResolvedReferenceType argument) {
        Set<String> names = new HashSet<>();
        names.add("java.lang.Object");
        List<ResolvedReferenceType> pending = new ArrayList<>();
        pending.add(argument);
        for (int i = 0; i < pending.size(); i++) {
            ResolvedReferenceTypeDeclaration owner = pending.get(i).getTypeDeclaration().orElse(null);
            if (owner == null || pending.size() > MAX_ANCESTORS) {
                return Set.of();
            }
            String name = owner.getQualifiedName();
            if (name == null || name.isEmpty()) {
                return Set.of();
            }
            if (names.add(name)) {
                pending.addAll(owner.getAncestors(false));
            }
        }
        return names;
    }

    public static SymbolReference<ResolvedMethodDeclaration> select(LibraryClass owner, TypeSolver solver,
            String name, List<ResolvedType> arguments, boolean staticOnly, List<ResolvedMethodDeclaration> group) {
        List<ResolvedMethodDeclaration> candidates = new ArrayList<>(group);
        for (ResolvedReferenceType parent : owner.getAncestors()) {
            ResolvedReferenceTypeDeclaration base = parent.getTypeDeclaration().orElse(null);
            if (base != null) {
                SymbolReference<ResolvedMethodDeclaration> inherited =
                        MethodResolutionLogic.solveMethodInType(base, name, arguments, staticOnly);
                if (inherited.isSolved()) {
                    candidates.add(inherited.getCorrespondingDeclaration());
                }
            }
        }
        return MethodResolutionLogic.findMostApplicable(candidates, name, arguments, solver);
    }

    public static Optional<MethodUsage> bind(LibraryClass owner, TypeSolver solver, String name,
            List<ResolvedType> arguments, Context context, List<ResolvedMethodDeclaration> group) {
        List<MethodUsage> usages = new ArrayList<>(group.size());
        for (ResolvedMethodDeclaration method : group) {
            usages.add(new MethodUsage(method));
        }
        for (ResolvedReferenceType parent : owner.getAncestors()) {
            parent.getTypeDeclaration().flatMap(base -> ContextHelper.solveMethodAsUsage(
                    base, name, arguments, context, List.of())).ifPresent(usages::add);
        }
        return MethodResolutionLogic.findMostApplicableUsage(usages, name, arguments, solver);
    }

    /** Запоминаем только описания из class-файла. Объект MethodUsage всегда строится заново. */
    public static final class Method extends JavassistMethodDeclaration {
        private final AtomicReferenceArray<ResolvedParameterDeclaration> arguments;
        private volatile List<ResolvedTypeParameterDeclaration> parameters;
        private volatile ResolvedType result;
        private final String rawParameter;
        private volatile ResolvedReferenceTypeDeclaration owner;

        public Method(CtMethod method, TypeSolver solver) {
            super(method, solver);
            this.arguments = new AtomicReferenceArray<>(super.getNumberOfParams());
            String descriptor = method.getSignature();
            rawParameter = arguments.length() == 1 && descriptor.startsWith("(L")
                    && (method.getModifiers() & AccessFlag.VARARGS) == 0
                    ? descriptor.substring(2, descriptor.indexOf(';')).replace('/', '.') : null;
        }

        public boolean accepts(Set<String> names) {
            return rawParameter == null || names.contains(rawParameter)
                    || rawParameter.indexOf('$') >= 0 && names.contains(rawParameter.replace('$', '.'));
        }

        @Override
        public ResolvedParameterDeclaration getParam(int index) {
            ResolvedParameterDeclaration parameter = arguments.get(index);
            if (parameter == null) {
                parameter = super.getParam(index);
                arguments.set(index, parameter);
            }
            return parameter;
        }

        @Override
        public ResolvedType getReturnType() {
            ResolvedType type = result;
            if (type == null) {
                type = super.getReturnType();
                result = type;
            }
            return type;
        }

        @Override
        public ResolvedReferenceTypeDeclaration declaringType() {
            ResolvedReferenceTypeDeclaration type = owner;
            if (type == null) {
                type = super.declaringType();
                owner = type;
            }
            return type;
        }

        @Override
        public List<ResolvedTypeParameterDeclaration> getTypeParameters() {
            List<ResolvedTypeParameterDeclaration> known = parameters;
            if (known == null) {
                known = List.copyOf(super.getTypeParameters());
                parameters = known;
            }
            // При согласовании параметров метода и класса JavaParser дополняет этот список.
            return new ArrayList<>(known);
        }
    }
}
