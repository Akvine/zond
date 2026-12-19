package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import ru.akvine.zond.loaders.ProjectDeclarations;

/** Разрешает обязательные зависимости Spring по объявлениям, видимым из конкретного класса. */
public final class BeanDependencyIndex {
    private final Map<TypeDeclaration<?>, String> concrete = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, Optional<String>> implementations = new IdentityHashMap<>();
    private final Map<String, Optional<String>> simpleNames = new HashMap<>();

    public void add(String key, ClassOrInterfaceDeclaration bean) {
        concrete.put(bean, key);
        register(simpleNames, bean.getNameAsString(), key);
        bean.getImplementedTypes().forEach(type -> register(simpleNames, type.getNameAsString(), key));
        bean.getExtendedTypes().forEach(type -> register(simpleNames, type.getNameAsString(), key));
        ProjectDeclarations.of(bean).ancestors(bean).forEach(type -> register(implementations, type, key));
    }

    // Два разных бина с одним именем дают неоднозначность. Один бин может упомянуть тип несколько раз.
    private <T> void register(Map<T, Optional<String>> index, T name, String key) {
        index.merge(name, Optional.of(key), (first, next) -> first.equals(next) ? first : Optional.empty());
    }

    public Set<String> requiredBy(ClassOrInterfaceDeclaration bean) {
        Set<String> result = new TreeSet<>();
        ProjectDeclarations declarations = ProjectDeclarations.of(bean);
        for (SpringBeans.Dependency dependency : SpringBeans.findDependencies(bean)) {
            if (dependency.deferred()) {
                continue;
            }
            Optional<TypeDeclaration<?>> declared = declarations.find(dependency.type(), bean);
            if (declared.isPresent()) {
                resolve(declared.get()).ifPresent(result::add);
            } else {
                simpleNames.getOrDefault(dependency.type(), Optional.empty()).ifPresent(result::add);
            }
        }
        return result;
    }

    public Optional<String> resolve(TypeDeclaration<?> declared) {
        String exact = concrete.get(declared);
        return exact != null ? Optional.of(exact) : implementations.getOrDefault(declared, Optional.empty());
    }
}
