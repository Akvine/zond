package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;

import java.util.ArrayList;
import java.util.List;

/** Имена классов в порядке наследования. Метаданные читаются без загрузки классов приложения. */
public final class ExceptionNames {
    private static final int MAX_DEPTH = 24;

    private ExceptionNames() {
    }

    public static List<String> hierarchy(ReferenceType type) {
        List<String> resolved = resolvedChain(type);
        if (!resolved.isEmpty()) {
            return resolved;
        }
        String written = type.isClassOrInterfaceType() ? type.asClassOrInterfaceType().getNameWithScope() : type.asString();
        return hierarchy(type, written);
    }

    public static List<String> hierarchy(Node site, String written) {
        List<String> simple = ExceptionHierarchy.of(site, simpleName(written));
        if (simple.isEmpty()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        names.add(qualified(site, written));
        for (int i = 1; i < simple.size(); i++) {
            names.add(qualified(site, simple.get(i)));
        }
        return List.copyOf(names);
    }

    public static List<String> resolvedChain(Type type) {
        synchronized (Types.class) {
            ResolvedType root = Types.resolve(type).orElse(null);
            if (root == null || !root.isReferenceType()) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            try {
                ResolvedReferenceType current = root.asReferenceType();
                while (current != null && names.size() < MAX_DEPTH) {
                    String name = current.getQualifiedName();
                    if (name.equals("java.lang.Object") || names.contains(name)) {
                        break;
                    }
                    names.add(qualified(type, name));
                    if (name.equals("java.lang.Throwable")) {
                        return List.copyOf(names);
                    }
                    ResolvedReferenceTypeDeclaration declaration = current.getTypeDeclaration().orElse(null);
                    if (declaration == null || !declaration.isClass()) {
                        break;
                    }
                    current = declaration.asClass().getSuperClass().orElse(null);
                }
            } catch (RuntimeException | StackOverflowError unavailable) {
                // Частичный classpath. Попробуем исходники и известные классы JDK.
                return List.of();
            }
            return List.of();
        }
    }

    public static String qualified(Node site, String name) {
        TypeDeclaration<?> declaration = ProjectDeclarations.of(site).find(name, site).orElse(null);
        if (declaration != null) {
            return binaryName(declaration);
        }
        if (name.indexOf('.') >= 0) {
            return name;
        }
        TypeImports imports = site.findCompilationUnit().map(TypeImports::of).orElse(null);
        if (imports != null) {
            for (String visible : imports.explicit()) {
                if (visible.endsWith("." + name)) {
                    return visible;
                }
            }
        }
        return ExceptionHierarchy.standardName(name);
    }

    public static String binaryName(TypeDeclaration<?> declaration) {
        String name = declaration.getNameAsString();
        Node owner = declaration.getParentNode().orElse(null);
        while (owner instanceof TypeDeclaration<?> enclosing) {
            name = enclosing.getNameAsString() + "$" + name;
            owner = enclosing.getParentNode().orElse(null);
        }
        String packageName = declaration.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName).orElse("");
        return packageName.isEmpty() ? name : packageName + "." + name;
    }

    public static String simpleName(String name) {
        return name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
    }
}
