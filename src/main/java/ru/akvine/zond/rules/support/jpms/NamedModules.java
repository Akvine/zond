package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.PerSources;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Имена классов и пакетов разрешаются только при однозначном владельце. */
public final class NamedModules {
    private static final PerSources<NamedModules> CACHE = new PerSources<>();
    private static final Set<String> JAVA_LANG = Set.of("Runnable", "String", "Object", "AutoCloseable", "Comparable",
            "Iterable", "CharSequence", "Appendable", "Cloneable", "Thread", "ClassLoader", "System",
            "Class", "Boolean", "Integer", "Long", "Double");
    private final Map<Path, NamedModule> roots = new LinkedHashMap<>();
    private final Map<String, NamedModule> byName = new HashMap<>();
    private final Map<String, NamedModule> packages = new HashMap<>();
    private final Map<CompilationUnit, NamedModule> owners = new IdentityHashMap<>();
    private final Map<String, TypeDeclaration<?>> declarations = new HashMap<>();
    private final Set<String> services = new HashSet<>();
    private final Set<String> providers = new HashSet<>();

    private NamedModules(List<SourceFile> sources) {
        for (SourceFile file : sources) {
            file.unit().getModule().ifPresent(declaration -> {
                NamedModule module = new NamedModule(file, declaration);
                roots.put(parent(file), module);
                unique(byName, module.name(), module);
            });
        }
        if (roots.isEmpty()) {
            return;
        }
        for (SourceFile file : sources) {
            if (file.unit().getModule().isEmpty()) {
                attach(file);
            }
        }
        for (NamedModule module : roots.values()) {
            indexServices(module);
        }
    }

    public static NamedModules of(List<SourceFile> sources) {
        return CACHE.get(sources, NamedModules::new);
    }

    public List<NamedModule> modules() {
        return List.copyOf(roots.values());
    }

    public NamedModule named(String name) {
        return byName.get(name);
    }

    public NamedModule ownerOfPackage(String name) {
        return packages.get(name);
    }

    public TypeDeclaration<?> declaration(String qualifiedName) {
        return declarations.get(qualifiedName);
    }

    public NamedModule owner(TypeDeclaration<?> type) {
        return type.findCompilationUnit().map(owners::get).orElse(null);
    }

    public boolean exported(TypeDeclaration<?> type) {
        if (roots.isEmpty()) {
            return false;
        }
        CompilationUnit unit = type.findCompilationUnit().orElse(null);
        NamedModule module = owners.get(unit);
        return module != null && unit.getPackageDeclaration()
                .map(pkg -> module.exported(pkg.getNameAsString())).orElse(false);
    }

    public boolean service(TypeDeclaration<?> type) {
        return !services.isEmpty() && type.getFullyQualifiedName().filter(services::contains).isPresent();
    }

    public boolean factory(TypeDeclaration<?> type) {
        return !providers.isEmpty() && type.getFullyQualifiedName().filter(providers::contains).isPresent();
    }

    /** В дескрипторе разрешены импорты, в том числе внешнего типа для вложенного провайдера. */
    public String resolve(String raw, CompilationUnit unit) {
        if (declarations.get(raw) != null) {
            return raw;
        }
        int dot = raw.indexOf('.');
        String first = dot < 0 ? raw : raw.substring(0, dot);
        String wildcard = null;
        for (ImportDeclaration entry : unit.getImports()) {
            String name = entry.getNameAsString();
            if (!entry.isAsterisk() && name.endsWith("." + first)) {
                return name + raw.substring(first.length());
            }
            if (entry.isAsterisk() && declarations.get(name + "." + raw) != null) {
                if (wildcard != null && !wildcard.equals(name)) {
                    return "";
                }
                wildcard = name;
            }
        }
        if (unit.getPackageDeclaration().isPresent()) {
            String own = unit.getPackageDeclaration().get().getNameAsString() + "." + raw;
            if (declarations.get(own) != null) {
                return own;
            }
        }
        if (wildcard != null) {
            return wildcard + "." + raw;
        }
        return JAVA_LANG.contains(raw) ? "java.lang." + raw : raw;
    }

    private void indexServices(NamedModule module) {
        CompilationUnit unit = module.descriptor().unit();
        for (ModuleDirective directive : module.declaration().getDirectives()) {
            if (directive instanceof ModuleUsesDirective uses) {
                services.add(resolve(uses.getName().asString(), unit));
            } else if (directive instanceof ModuleProvidesDirective provides) {
                services.add(resolve(provides.getName().asString(), unit));
                for (Name name : provides.getWith()) {
                    String implementation = resolve(name.asString(), unit);
                    providers.add(implementation);
                    services.add(implementation);
                }
            }
        }
    }

    private void attach(SourceFile file) {
        for (Path dir = parent(file); dir != null; dir = dir.getParent()) {
            NamedModule module = roots.get(dir);
            if (module != null) {
                module.add(file);
                owners.put(file.unit(), module);
                file.unit().getPackageDeclaration().ifPresent(pkg -> unique(packages, pkg.getNameAsString(), module));
                file.unit().getTypes().forEach(this::collect);
                return;
            }
        }
    }

    private void collect(TypeDeclaration<?> type) {
        type.getFullyQualifiedName().ifPresent(qualified -> unique(declarations, qualified, type));
        for (BodyDeclaration<?> member : type.getMembers()) {
            if (member instanceof TypeDeclaration<?> nested) {
                collect(nested);
            }
        }
    }

    private static Path parent(SourceFile file) {
        return file.path().toAbsolutePath().normalize().getParent();
    }

    private static <T> void unique(Map<String, T> owners, String key, T value) {
        if (owners.containsKey(key) && owners.get(key) != value) {
            owners.put(key, null);
        } else {
            owners.put(key, value);
        }
    }
}
