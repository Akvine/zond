package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.JavacModules;
import ru.akvine.zond.rules.support.jpms.ModuleChecks.Kind;

import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Видимость на этапе компиляции. opens не заменяет exports, а обычный requires не передаётся дальше. */
public final class ModuleAccess {
    private final ModuleChecks checks;
    private final NamedModules names;
    private final Set<String> missingDependencies = new HashSet<>();

    public ModuleAccess(ModuleChecks checks) {
        this.checks = checks;
        this.names = checks.names();
    }

    /** Описатели библиотек текущего JDK. Классы из анализируемого проекта не загружаются. */
    public static final class Platform {
        private static final Map<String, ModuleDescriptor> MODULES = modules();
        private static final Map<String, String> PACKAGES = packages();

        private Platform() {
        }

        private static Map<String, ModuleDescriptor> modules() {
            Map<String, ModuleDescriptor> modules = new HashMap<>();
            for (ModuleReference reference : ModuleFinder.ofSystem().findAll()) {
                ModuleDescriptor descriptor = reference.descriptor();
                if (descriptor.name().startsWith("java.")) {
                    modules.put(descriptor.name(), descriptor);
                }
            }
            return Map.copyOf(modules);
        }

        private static Map<String, String> packages() {
            Map<String, String> result = new HashMap<>();
            for (ModuleDescriptor module : MODULES.values()) {
                for (ModuleDescriptor.Exports export : module.exports()) {
                    if (!export.isQualified()) {
                        result.put(export.source(), module.name());
                    }
                }
            }
            return Map.copyOf(result);
        }
    }

    public record Readability(Set<String> modules, boolean complete, JavacModules options) {
    }

    public void check(NamedModule module, JavacModules options) {
        missingDependencies.clear();
        Readability visible = reachable(module, options);
        splitPackages(module, visible);
        descriptorTypes(module, visible);
        for (SourceFile source : module.sources()) {
            if (source.unit().getPackageDeclaration().isEmpty() && !source.unit().getTypes().isEmpty()) {
                checks.add(Kind.UNNAMED, source, source.unit().getType(0), "Тип в модуле " + module.name()
                        + " должен принадлежать именованному пакету.");
            }
            Set<String> seen = new HashSet<>();
            for (ImportDeclaration entry : source.unit().getImports()) {
                String name = entry.getNameAsString();
                if (!entry.isAsterisk() && name.lastIndexOf('.') > 0) {
                    name = name.substring(0, name.lastIndexOf('.'));
                }
                checkReference(module, visible, source, entry, name, seen);
            }
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (annotation.getName().getQualifier().isPresent()) {
                    String pkg = annotation.getName().getQualifier().get().asString();
                    checkReference(module, visible, source, annotation, pkg, seen);
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                Expression receiver = call.getScope().orElse(null);
                if (receiver instanceof FieldAccessExpr access && access.getScope().isFieldAccessExpr()
                        && Character.isUpperCase(access.getNameAsString().charAt(0))) {
                    String qualifier = access.getScope().toString();
                    if (qualifier.startsWith("java.") || qualifier.startsWith("javax.")
                            || names.declaration(qualifier + "." + access.getNameAsString()) != null) {
                        checkReference(module, visible, source, call, qualifier, seen);
                    }
                }
            }
            for (ClassOrInterfaceType type : source.nodesOf(ClassOrInterfaceType.class)) {
                if (type.getScope().isPresent() && !nestedQualifier(type)) {
                    checkReference(module, visible, source, type, type.getScope().get().getNameWithScope(), seen);
                }
            }
        }
    }

    private void splitPackages(NamedModule module, Readability readable) {
        Map<String, String> visible = new HashMap<>();
        for (String name : readable.modules().stream().sorted().toList()) {
            NamedModule dependency = names.named(name);
            if (dependency == null || dependency == module) {
                continue;
            }
            for (String pkg : dependency.exports()) {
                if (!dependency.declares(pkg) || !dependency.exportedTo(pkg, module.name())) {
                    continue;
                }
                String previous = visible.putIfAbsent(pkg, name);
                if (previous != null) {
                    checks.add(Kind.SPLIT_PACKAGE, module.descriptor(), module.declaration(),
                            "Модуль " + module.name() + " получает пакет " + pkg + " сразу из " + previous
                                    + " и " + name + ". Оставьте одного поставщика пакета.");
                }
            }
        }
    }

    private void descriptorTypes(NamedModule module, Readability readable) {
        Set<String> seen = new HashSet<>();
        SourceFile source = module.descriptor();
        for (ModuleDirective directive : module.declaration().getDirectives()) {
            String type;
            if (directive instanceof ModuleUsesDirective uses) {
                type = uses.getName().asString();
            } else if (directive instanceof ModuleProvidesDirective provider) {
                type = provider.getName().asString();
            } else {
                continue;
            }
            String full = names.resolve(type, source.unit());
            int separator = full.lastIndexOf('.');
            if (separator > 0) {
                checkReference(module, readable, source, directive, full.substring(0, separator), seen);
            }
        }
    }

    private boolean nestedQualifier(ClassOrInterfaceType type) {
        return type.getParentNode().orElse(null) instanceof ClassOrInterfaceType parent
                && parent.getScope().orElse(null) == type;
    }

    private void checkReference(NamedModule module, Readability readable, SourceFile source, Node reference,
                                String name, Set<String> seen) {
        String pkg = name;
        while (!pkg.isEmpty()) {
            if (module.declares(pkg)) {
                return;
            }
            NamedModule owner = names.ownerOfPackage(pkg);
            String ownerName = owner == null ? Platform.PACKAGES.get(pkg) : owner.name();
            if (ownerName != null) {
                if (!seen.add(pkg) || module.name().equals(ownerName)) {
                    return;
                }
                if (!readable.modules().contains(ownerName)) {
                    if (readable.complete() && missingDependencies.add(ownerName)) {
                        // Исправляется декларация зависимостей модуля, даже если пакет нужен генерируемым классам.
                        int line = reference.getBegin().map(position -> position.line).orElse(1);
                        checks.add(Kind.READS, module.descriptor(), module.declaration(),
                                "Модуль " + module.name() + " не читает " + ownerName + ". Пакет " + pkg
                                        + " используется в " + source.path().getFileName() + ":" + line
                                        + ". Проверьте requires " + ownerName + ".");
                    }
                } else if (owner != null && !owner.exportedTo(pkg, module.name())
                        && !readable.options().exportedTo(ownerName, pkg, module.name())) {
                    checks.add(Kind.ACCESS, source, reference, "Модуль " + ownerName + " не экспортирует " + pkg
                            + " в " + module.name() + ". Для компиляции проверьте адресатов exports.");
                }
                return;
            }
            int split = pkg.lastIndexOf('.');
            if (split < 0) {
                return;
            }
            pkg = pkg.substring(0, split);
        }
    }

    private Readability reachable(NamedModule module, JavacModules options) {
        Set<String> result = new HashSet<>();
        result.add("java.base");
        result.add(module.name());
        Deque<String> queue = new ArrayDeque<>(module.dependencies().keySet());
        queue.addAll(options.reads(module.name()));
        boolean complete = true;
        while (!queue.isEmpty()) {
            String name = queue.removeFirst();
            if (!result.add(name)) {
                continue;
            }
            NamedModule dependency = names.named(name);
            if (dependency != null) {
                dependency.dependencies().forEach((required, directive) -> {
                    if (directive.isTransitive()) {
                        queue.addLast(required);
                    }
                });
            } else if (Platform.MODULES.containsKey(name)) {
                for (ModuleDescriptor.Requires edge : Platform.MODULES.get(name).requires()) {
                    if (edge.modifiers().contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE)) {
                        queue.addLast(edge.name());
                    }
                }
            } else {
                // У неизвестной зависимости может быть собственный requires transitive.
                complete = false;
            }
        }
        return new Readability(result, complete, options);
    }
}
