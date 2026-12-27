package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.modules.ModuleDeclaration;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleExportsDirective;
import com.github.javaparser.ast.modules.ModuleRequiresDirective;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Одна корневая папка с module-info.java. Состав модуля ограничен файлами текущего снимка. */
public final class NamedModule {
    private final SourceFile descriptor;
    private final ModuleDeclaration declaration;
    private final List<SourceFile> sources = new ArrayList<>();
    private final Map<String, ModuleRequiresDirective> requires = new LinkedHashMap<>();
    private final Map<String, ModuleExportsDirective> exports = new LinkedHashMap<>();
    private final Set<String> packages = new LinkedHashSet<>();

    public NamedModule(SourceFile file, ModuleDeclaration declaration) {
        this.descriptor = file;
        this.declaration = declaration;
        for (ModuleDirective directive : declaration.getDirectives()) {
            if (directive instanceof ModuleRequiresDirective dependency) {
                requires.putIfAbsent(dependency.getName().asString(), dependency);
            } else if (directive instanceof ModuleExportsDirective access) {
                exports.putIfAbsent(access.getName().asString(), access);
            }
        }
    }

    public String name() {
        return declaration.getName().asString();
    }

    public SourceFile descriptor() {
        return descriptor;
    }

    public ModuleDeclaration declaration() {
        return declaration;
    }

    public void add(SourceFile file) {
        sources.add(file);
        file.unit().getPackageDeclaration().ifPresent(declared -> packages.add(declared.getNameAsString()));
    }

    public List<SourceFile> sources() {
        return List.copyOf(sources);
    }

    public Map<String, ModuleRequiresDirective> dependencies() {
        return java.util.Collections.unmodifiableMap(requires);
    }

    public boolean declares(String packageName) {
        return packages.contains(packageName);
    }

    public Set<String> exports() {
        return java.util.Collections.unmodifiableSet(exports.keySet());
    }

    public boolean exported(String packageName) {
        return exports.containsKey(packageName);
    }

    public boolean exportedTo(String packageName, String consumer) {
        ModuleExportsDirective rule = exports.get(packageName);
        if (rule == null) {
            return false;
        }
        List<Name> targets = rule.getModuleNames();
        return targets.isEmpty() || targets.stream().anyMatch(target -> target.asString().equals(consumer));
    }
}
