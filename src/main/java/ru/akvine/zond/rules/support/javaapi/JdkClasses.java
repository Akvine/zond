package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.StandardOverloads;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Разрешает только публичные классы экспортированных пакетов JDK. Байт-код приложения не загружается. */
public final class JdkClasses {
    private static final Map<String, Module> PACKAGES = platformPackages();
    private final TypeImports imports;
    private final ProjectDeclarations project;
    private final Map<String, Class<?>> resolved = new HashMap<>();

    public JdkClasses(CompilationUnit unit) {
        imports = TypeImports.of(unit);
        project = ProjectDeclarations.of(unit);
    }

    public static Map<String, Module> platformPackages() {
        Map<String, Module> packages = new HashMap<>();
        for (Module module : ModuleLayer.boot().modules()) {
            if (!module.getName().startsWith("java.") || module.getClassLoader() != null
                    && module.getClassLoader() != ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            for (String name : module.getPackages()) {
                if (module.isExported(name) && (name.startsWith("java.") || name.startsWith("javax."))) {
                    packages.put(name, module);
                }
            }
        }
        return Map.copyOf(packages);
    }

    public static Class<?> platform(String name) {
        int dot = name.lastIndexOf('.');
        while (dot > 0) {
            Module module = PACKAGES.get(name.substring(0, dot));
            if (module != null) {
                String binary = name.substring(0, dot + 1) + name.substring(dot + 1).replace('.', '$');
                try {
                    Class<?> type = Class.forName(module, binary);
                    return type != null && Modifier.isPublic(type.getModifiers()) && name.equals(type.getCanonicalName())
                            ? type : null;
                } catch (LinkageError | SecurityException unavailable) {
                    return null;
                }
            }
            dot = name.lastIndexOf('.', dot - 1);
        }
        return null;
    }

    public Class<?> resolve(Node use, String name) {
        if (name.isEmpty() || name.length() > 256) {
            return null;
        }
        int dot = name.indexOf('.');
        String first = dot < 0 ? name : name.substring(0, dot);
        if (LibraryTypes.parameter(use, first).isPresent() || project.find(first, use).isPresent()) {
            return null;
        }
        if (!resolved.containsKey(name)) {
            resolved.put(name, lookup(name, first));
        }
        return resolved.get(name);
    }

    public Class<?> lookup(String name, String first) {
        if (name.startsWith("java.") || name.startsWith("javax.")) {
            return platform(name);
        }
        if (!Character.isUpperCase(first.codePointAt(0))) {
            return null;
        }
        for (String explicit : imports.explicit()) {
            if (explicit.endsWith("." + first)) {
                return platform(explicit + name.substring(first.length()));
            }
        }
        Class<?> candidate = platform("java.lang." + name);
        for (String wildcard : imports.wildcards()) {
            if (!PACKAGES.containsKey(wildcard)) {
                continue;
            }
            Class<?> type = platform(wildcard + "." + name);
            if (type != null) {
                if (candidate != null && candidate != type) {
                    return null;
                }
                candidate = type;
            }
        }
        return candidate;
    }

    public JdkType written(Type input) {
        return written(input, 0);
    }

    public JdkType written(Type input, int depth) {
        if (input == null || depth >= 12) {
            return null;
        }
        if (input.isVoidType()) {
            return JdkType.of(void.class);
        }
        Type element = input.getElementType();
        if (element.isPrimitiveType()) {
            return JdkType.of(StandardOverloads.named(element.asString())).array(input.getArrayLevel());
        }
        if (!(element instanceof ClassOrInterfaceType named)) {
            return null;
        }
        Class<?> type = resolve(named, named.getNameWithScope());
        if (type == null) {
            return null;
        }
        if (named.getTypeArguments().isEmpty()) {
            return JdkType.erasedUse(type).array(input.getArrayLevel());
        }
        List<JdkType> arguments = List.of();
        if (!named.getTypeArguments().get().isEmpty()) {
            arguments = new ArrayList<>();
            for (Type argument : named.getTypeArguments().get()) {
                JdkType actual = written(argument, depth + 1);
                if (actual == null) {
                    return JdkType.of(type).array(input.getArrayLevel());
                }
                arguments.add(actual);
            }
        }
        return new JdkType(type, arguments).array(input.getArrayLevel());
    }
}
