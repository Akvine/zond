package ru.akvine.zond.rules.support.architecture;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ReferencedImports;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Локальный индекс типов. Конфликтующие полные имена нельзя разрешать только по порядку файлов. */
public final class ProjectTypeUses {
    /** javac встраивает литералы статических констант. Для сборки зависимость от исходника сохраняется. */
    public enum View {
        SOURCE, COMPILED
    }

    public record Declaration(String name, String pack, TypeDeclaration<?> type, SourceFile file) {
    }

    public record Use(Declaration target, Node site) {
    }

    private final Map<String, Declaration> types = new LinkedHashMap<>();
    private final Set<String> ambiguous = new HashSet<>();

    public ProjectTypeUses(List<SourceFile> sources) {
        for (SourceFile source : sources) {
            String pack = packageName(source);
            for (TypeDeclaration<?> type : source.unit().getTypes()) {
                String name = pack.isEmpty() ? type.getNameAsString() : pack + "." + type.getNameAsString();
                if (types.putIfAbsent(name, new Declaration(name, pack, type, source)) != null) {
                    ambiguous.add(name);
                }
            }
        }
        ambiguous.forEach(types::remove);
    }

    public static String packageName(SourceFile source) {
        return source.unit().getPackageDeclaration().map(declaration -> declaration.getNameAsString()).orElse("");
    }

    public Collection<Declaration> declarations() {
        return types.values();
    }

    public List<Use> references(SourceFile file, View view) {
        return new FileTypeUses(file, types, view).collect();
    }

    public Declaration resolve(SourceFile file, String name) {
        return new ReferencedImports(file, types).resolve(name);
    }
}
