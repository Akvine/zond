package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.jpms.ModuleChecks.Kind;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/** Выбирает способ создания сервиса до проверки класса и его конструкторов. */
public final class ServiceProviders {
    private static final Set<String> GENERATED = Set.of("NoArgsConstructor", "Builder", "SuperBuilder",
            "AllArgsConstructor", "RequiredArgsConstructor", "Data", "Value");

    private ServiceProviders() {
    }

    public static void check(ModuleChecks checks, NamedModule module, Name site, String service, String provider) {
        NamedModules names = checks.names();
        TypeDeclaration<?> type = names.declaration(provider);
        if (type == null) {
            return;
        }
        if (names.owner(type) != module || !visible(type)) {
            checks.add(Kind.OWNER, module.descriptor(), site,
                    "Провайдер " + provider + " должен быть публичным типом модуля " + module.name() + ".");
            return;
        }
        MethodDeclaration factory = factory(type);
        if (factory != null) {
            if (wrongFactory(names, factory, service)) {
                checks.add(Kind.FACTORY, module.descriptor(), site, "Метод " + provider
                        + ".provider() должен возвращать " + service + " или его подтип.");
            } else if (ModuleValues.singleReturn(factory).map(ModuleValues::resolve)
                    .filter(value -> value.isNullLiteralExpr()).isPresent()) {
                checks.add(Kind.NULL_PROVIDER, module.descriptor(), site,
                        "Фабрика " + provider + ".provider() возвращает null. При создании провайдера "
                                + "ServiceLoader выбросит ServiceConfigurationError.");
            }
            return;
        }
        if (notInstantiable(type)) {
            checks.add(Kind.INSTANTIATION, module.descriptor(), site, "Нельзя создать " + provider
                    + " без экземпляра внешнего класса или конкретной реализации. Проверьте фабрику provider().");
        } else if (incompatible(names, provider, service)) {
            checks.add(Kind.SUBTYPE, module.descriptor(), site,
                    "Класс " + provider + " не реализует " + service + " и не объявляет фабрику provider().");
        } else if (!noArgumentConstructor(type)) {
            checks.add(Kind.CONSTRUCTOR, module.descriptor(), site, "У " + provider
                    + " нет публичного конструктора без аргументов или метода public static provider().");
        }
    }

    private static boolean visible(TypeDeclaration<?> type) {
        return type.isPublic() || interfaceParent(type);
    }

    private static boolean interfaceParent(TypeDeclaration<?> type) {
        return type.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration container
                && container.isInterface();
    }

    private static MethodDeclaration factory(TypeDeclaration<?> type) {
        boolean contract = type instanceof ClassOrInterfaceDeclaration owner && owner.isInterface();
        for (MethodDeclaration method : type.getMethodsByName("provider")) {
            if (method.isStatic() && method.getParameters().isEmpty()
                    && (method.isPublic() || contract && !method.isPrivate())) {
                return method;
            }
        }
        return null;
    }

    private static boolean notInstantiable(TypeDeclaration<?> type) {
        return type instanceof ClassOrInterfaceDeclaration declaration
                && (declaration.isAbstract() || declaration.isInterface()
                || declaration.isNestedType() && !declaration.isStatic() && !interfaceParent(declaration));
    }

    private static boolean noArgumentConstructor(TypeDeclaration<?> type) {
        if (type instanceof EnumDeclaration) {
            return false;
        }
        if (Annotations.hasAny(type, GENERATED)) {
            return true;
        }
        for (ConstructorDeclaration constructor : type.getConstructors()) {
            if (constructor.isPublic() && constructor.getParameters().isEmpty()) {
                return true;
            }
        }
        if (type instanceof RecordDeclaration record) {
            return record.getParameters().isEmpty();
        }
        return type.getConstructors().isEmpty();
    }

    private static boolean wrongFactory(NamedModules names, MethodDeclaration method, String service) {
        if (method.getType().isArrayType()) {
            return !Set.of("java.lang.Object", "java.lang.Cloneable", "java.io.Serializable").contains(service);
        }
        if (!method.getType().isClassOrInterfaceType()) {
            return method.getType().isVoidType() || method.getType().isPrimitiveType();
        }
        String written = method.getType().asClassOrInterfaceType().getNameWithScope();
        String result = names.resolve(written, method.findCompilationUnit().orElseThrow());
        if (result.equals(service) || service.equals("java.lang.Object")) {
            return false;
        }
        if (Set.of("java.lang.String", "java.lang.Object", "java.lang.Class", "java.lang.Integer",
                "java.lang.Long", "java.lang.Double", "java.lang.Boolean").contains(result)) {
            return names.declaration(service) != null;
        }
        return incompatible(names, result, service);
    }

    private static boolean incompatible(NamedModules names, String candidate, String service) {
        if (service.equals("java.lang.Object") || candidate.equals(service) || service.isEmpty()
                || names.declaration(candidate) == null) {
            return false;
        }
        Deque<String> queue = new ArrayDeque<>();
        queue.add(candidate);
        Set<String> visited = new HashSet<>();
        while (!queue.isEmpty()) {
            String name = queue.removeFirst();
            if (!visited.add(name)) {
                continue;
            }
            TypeDeclaration<?> type = names.declaration(name);
            if (type == null || name.equals(service)) {
                // Внешний предок может реализовывать сервис. Без описания его иерархии вывода нет.
                return false;
            }
            CompilationUnit unit = type.findCompilationUnit().orElseThrow();
            for (ClassOrInterfaceType parent : ProjectDeclarations.declaredParents(type)) {
                queue.addLast(names.resolve(parent.getNameWithScope(), unit));
            }
        }
        return true;
    }
}
