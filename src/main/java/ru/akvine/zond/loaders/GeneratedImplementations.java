package ru.akvine.zond.loaders;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.models.SourceFile;

/** В delombok лежит копия того же класса. Из неё достаточно сохранить соответствие метода полю. */
public final class GeneratedImplementations {
    private static final DataKey<Map<String, String>> READS = new DataKey<>() {};
    private static final Set<String> OUTPUT = Set.of("build", "target", "out");
    private static final Set<String> GENERATED = Set.of("generated", "generated-sources", "delombok");

    public record Key(Path module, String qualifiedName) {}

    private GeneratedImplementations() {}

    public static boolean isBuildDirectory(String name) {
        return OUTPUT.contains(name);
    }

    public static boolean isGeneratedDirectory(String name) {
        return GENERATED.contains(name);
    }

    public static List<Path> merge(Path root, List<SourceFile> sources) {
        Map<Key, List<SourceFile>> outputs = new HashMap<>();
        Map<Key, SourceFile> originals = new HashMap<>();
        Set<Key> ambiguous = new HashSet<>();
        for (SourceFile source : sources) {
            Path relative = root.relativize(source.path());
            if (source.unit().getTypes().size() != 1) {
                continue;
            }
            String name = source.unit().getType(0).getFullyQualifiedName().orElse("");
            if (name.isBlank()) {
                continue;
            }
            Path module = root;
            for (int i = 0; i < relative.getNameCount() - 1; i++) {
                String segment = relative.getName(i).toString();
                Key key = new Key(module, name);
                if (segment.equals("src")) {
                    if (originals.putIfAbsent(key, source) != null) {
                        ambiguous.add(key);
                    }
                    break;
                }
                if (isBuildDirectory(segment)) {
                    if (isGeneratedDirectory(relative.getName(i + 1).toString())) {
                        outputs.computeIfAbsent(key, ignored -> new ArrayList<>()).add(source);
                    }
                    break;
                }
                module = module.resolve(segment);
            }
        }
        Set<Path> duplicates = new HashSet<>();
        for (Map.Entry<Key, List<SourceFile>> entry : outputs.entrySet()) {
            List<SourceFile> group = entry.getValue();
            SourceFile first = group.getFirst();
            SourceFile original = originals.get(entry.getKey());
            if (original == null) {
                // MapStruct и другие генераторы иногда оставляют одинаковую реализацию в Maven и Gradle.
                for (int i = 1; i < group.size(); i++) {
                    if (first.unit().equals(group.get(i).unit())) {
                        duplicates.add(group.get(i).path());
                    }
                }
            } else if (!ambiguous.contains(entry.getKey()) && group.stream().allMatch(GeneratedImplementations::delombok)) {
                if (group.stream().allMatch(copy -> first.unit().equals(copy.unit()))) {
                    index(original.unit().getType(0), first.unit().getType(0));
                }
                group.forEach(copy -> duplicates.add(copy.path()));
            }
        }
        List<Path> copies = new ArrayList<>();
        sources.removeIf(source -> {
            if (duplicates.contains(source.path())) {
                copies.add(source.path());
                return true;
            }
            return false;
        });
        return copies;
    }

    public static boolean delombok(SourceFile source) {
        for (Path part : source.path()) {
            if (part.toString().equals("delombok")) {
                return true;
            }
        }
        return false;
    }

    public static void index(TypeDeclaration<?> owner, TypeDeclaration<?> expanded) {
        Map<String, String> reads = new HashMap<>();
        for (MethodDeclaration method : expanded.getMethods()) {
            BlockStmt body = method.getBody().orElse(null);
            if (method.isStatic() || method.isPrivate() || !method.getParameters().isEmpty()
                    || body == null || body.getStatements().size() != 1
                    || !(body.getStatement(0) instanceof ReturnStmt result)
                    || owner.getMethodsByName(method.getNameAsString()).stream().anyMatch(m -> m.getParameters().isEmpty())) {
                continue;
            }
            Expression value = result.getExpression().orElse(null);
            if (value == null || !(value.isNameExpr()
                    || value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr())) {
                continue;
            }
            String field = value.isNameExpr() ? value.asNameExpr().getNameAsString()
                    : value.asFieldAccessExpr().getNameAsString();
            if (matches(owner, method, field) && matches(expanded, method, field)) {
                reads.put(method.getNameAsString(), field);
            }
        }
        owner.setData(READS, Map.copyOf(reads));
    }

    public static boolean matches(TypeDeclaration<?> owner, MethodDeclaration method, String name) {
        return owner.getFieldByName(name).filter(field -> !field.isStatic())
                .map(field -> field.getVariables().stream().anyMatch(variable ->
                        variable.getNameAsString().equals(name) && variable.getType().equals(method.getType())))
                .orElse(false);
    }

    public static Map<String, String> getters(TypeDeclaration<?> owner) {
        return owner.containsData(READS) ? owner.getData(READS) : Map.of();
    }
}
