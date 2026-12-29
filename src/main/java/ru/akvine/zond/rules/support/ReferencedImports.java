package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Name;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses;
import ru.akvine.zond.rules.support.architecture.ProjectTypeUses.Declaration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Разрешение только в текущем пакете, по явному импорту или однозначному импорту со звёздочкой. */
public final class ReferencedImports {
    private final String pack;
    private final Map<String, Declaration> index;
    private final Map<String, String> imported = new HashMap<>();
    private final List<String> wildcards = new ArrayList<>();
    private final List<ImportDeclaration> statics = new ArrayList<>();

    public ReferencedImports(SourceFile file, Map<String, Declaration> index) {
        this.index = index;
        pack = ProjectTypeUses.packageName(file);
        for (ImportDeclaration item : file.unit().getImports()) {
            if (item.isStatic()) {
                statics.add(item);
            } else if (item.isAsterisk()) {
                wildcards.add(item.getNameAsString());
            } else {
                imported.put(item.getName().getIdentifier(), item.getNameAsString());
            }
        }
    }

    public boolean hasStaticImports() {
        return !statics.isEmpty();
    }

    public Declaration resolve(String name) {
        if (name.startsWith("java.")) {
            return null;
        }
        int dot = name.indexOf('.');
        if (dot >= 0) {
            Declaration qualified = enclosingType(name);
            if (qualified != null) {
                return qualified;
            }
        }
        String simple = dot < 0 ? name : name.substring(0, dot);
        String explicit = imported.get(simple);
        if (explicit != null) {
            return enclosingType(explicit);
        }
        Declaration local = index.get(pack + "." + simple);
        if (local != null) {
            return local;
        }
        Declaration result = null;
        for (String wildcard : wildcards) {
            Declaration candidate = index.get(wildcard + "." + simple);
            if (candidate == null) {
                continue;
            }
            if (result != null && result != candidate) {
                return null;
            }
            result = candidate;
        }
        return result;
    }

    private Declaration enclosingType(String name) {
        String current = name;
        while (true) {
            Declaration match = index.get(current);
            if (match != null) {
                return match;
            }
            int dot = current.lastIndexOf('.');
            if (dot <= 0) {
                return null;
            }
            current = current.substring(0, dot);
        }
    }

    public Declaration staticImport(String name, boolean method) {
        Declaration result = null;
        for (ImportDeclaration item : statics) {
            if (!item.isAsterisk() && !item.getName().getIdentifier().equals(name)) {
                continue;
            }
            String target = item.isAsterisk() ? item.getNameAsString()
                    : item.getName().getQualifier().map(Name::asString).orElse("");
            Declaration owner = index.get(target);
            if (owner == null || !hasMember(owner, name, method)) {
                continue;
            }
            if (result != null && result != owner) {
                return null;
            }
            result = owner;
        }
        return result;
    }

    public boolean hasMember(Declaration owner, String name, boolean method) {
        DeclaredMembers declarations = DeclaredMembers.of(owner.type());
        if (method) {
            for (MethodDeclaration candidate : declarations.methods(name)) {
                if (candidate.isStatic()) {
                    return true;
                }
            }
            return false;
        }
        return declarations.field(name).isPresent() || owner.type().isEnumDeclaration()
                && owner.type().asEnumDeclaration().getEntries().stream()
                .anyMatch(entry -> entry.getNameAsString().equals(name));
    }

}
