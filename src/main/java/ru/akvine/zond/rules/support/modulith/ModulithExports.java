package ru.akvine.zond.rules.support.modulith;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Declaration;
import ru.akvine.zond.rules.support.modulith.ModulithLayout.Boundary;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Именованный интерфейс на пакете открывает этот пакет. На типе он также может открыть типы публичного API. */
public final class ModulithExports {
    private final Map<String, Set<String>> exposed = new HashMap<>();
    private final Map<String, Set<String>> interfaces = new HashMap<>();
    private final ModulithLayout layout;
    private final ProjectTypeUses types;

    public ModulithExports(ModulithLayout layout, ProjectTypeUses types, ProjectClasses classes) {
        this.layout = layout;
        this.types = types;
        for (Declaration type : types.declarations()) {
            Boundary module = layout.owner(type.pack()).orElse(null);
            if (module == null || !type.type().isPublic()) {
                continue;
            }
            Set<String> names = layout.exposed(type.pack());
            names.forEach(name -> expose(module, type, name));
            Optional<AnnotationExpr> named = ModulithMetadata.find(type.type(), "NamedInterface");
            if (named.isPresent()) {
                AnnotationExpr annotation = named.get();
                boolean propagate = ModulithMetadata.enabled(annotation, "propagate", true);
                for (String name : ModulithMetadata.interfaces(annotation, type.pack(), classes)) {
                    export(module, type, name, propagate);
                }
            } else if (names.isEmpty() && (module.pack().equals(type.pack()) || module.open())) {
                expose(module, type, "");
            }
        }
    }

    public Set<String> exports(Declaration type) {
        return exposed.getOrDefault(type.name(), Set.of());
    }

    public boolean declares(Boundary module, String name) {
        Set<String> names = interfaces.getOrDefault(module.pack(), Set.of());
        return name.isEmpty() || name.equals("*") || name.equals("**") || names.contains("*") || names.contains(name);
    }

    private void expose(Boundary module, Declaration type, String name) {
        exposed.computeIfAbsent(type.name(), ignored -> new HashSet<>()).add(name);
        interfaces.computeIfAbsent(module.pack(), ignored -> new HashSet<>()).add(name);
    }

    private void export(Boundary module, Declaration origin, String name, boolean propagate) {
        Deque<Declaration> pending = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        pending.add(origin);
        while (!pending.isEmpty()) {
            Declaration current = pending.remove();
            if (!visited.add(current.name())) {
                continue;
            }
            expose(module, current, name);
            if (!propagate) {
                continue;
            }
            for (Type signature : signatures(current.type())) {
                for (ClassOrInterfaceType component : signature.findAll(ClassOrInterfaceType.class)) {
                    Declaration related = types.resolve(current.file(), component.getNameWithScope());
                    if (related != null && related.type().isPublic()
                            && layout.owner(related.pack()).filter(owner -> owner == module).isPresent()) {
                        pending.add(related);
                    }
                }
            }
        }
    }

    private List<Type> signatures(TypeDeclaration<?> owner) {
        List<Type> result = new ArrayList<>();
        boolean contract = owner.isClassOrInterfaceDeclaration() && owner.asClassOrInterfaceDeclaration().isInterface();
        for (MethodDeclaration method : owner.getMethods()) {
            if (method.isPublic() || contract && !method.isPrivate()) {
                result.add(method.getType());
                method.getParameters().forEach(parameter -> result.add(parameter.getType()));
            }
        }
        for (ConstructorDeclaration constructor : owner.getConstructors()) {
            if (constructor.isPublic()) {
                constructor.getParameters().forEach(parameter -> result.add(parameter.getType()));
            }
        }
        if (owner.isRecordDeclaration()) {
            owner.asRecordDeclaration().getParameters().forEach(parameter -> result.add(parameter.getType()));
        }
        return result;
    }
}
