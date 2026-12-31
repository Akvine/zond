package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceIndexes;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Статические импорты и объявления, которые их затеняют в пределах одного дерева исходного кода. */
public final class StaticMemberImports {
    private static final DataKey<StaticMemberImports> KEY = new DataKey<>() {};
    private static final StaticMemberImports EMPTY = new StaticMemberImports(Map.of(), Set.of());

    private final Map<String, String> explicit;
    private final Set<String> wildcards;
    private final SourceIndexes.Slot<Map<Node, Set<String>>> methods = new SourceIndexes.Slot<>();

    private StaticMemberImports(Map<String, String> explicit, Set<String> wildcards) {
        this.explicit = explicit;
        this.wildcards = wildcards;
    }

    public static void install(CompilationUnit unit) {
        unit.setData(KEY, read(unit));
    }

    public static StaticMemberImports of(CompilationUnit unit) {
        return unit.containsData(KEY) ? unit.getData(KEY) : read(unit);
    }

    private static StaticMemberImports read(CompilationUnit unit) {
        if (unit.getImports().stream().noneMatch(ImportDeclaration::isStatic)) {
            return EMPTY;
        }
        Map<String, String> owners = new HashMap<>();
        Set<String> stars = new HashSet<>();
        for (ImportDeclaration item : unit.getImports()) {
            if (!item.isStatic()) {
                continue;
            }
            String fullName = item.getNameAsString();
            if (item.isAsterisk()) {
                stars.add(fullName);
                continue;
            }
            int dot = fullName.lastIndexOf('.');
            if (dot > 0) {
                String member = fullName.substring(dot + 1);
                String owner = fullName.substring(0, dot);
                // Два разных явных владельца требуют разрешения перегрузки.
                owners.merge(member, owner, (left, right) -> left.equals(right) ? left : "");
            }
        }
        return new StaticMemberImports(Map.copyOf(owners), Set.copyOf(stars));
    }

    public boolean mayProvide(String name) {
        return explicit.containsKey(name) || !wildcards.isEmpty();
    }

    /** Явный импорт имеет приоритет. Конфликт владельцев не разрешаем по порядку строк в файле. */
    public Set<String> owners(String name) {
        String selected = explicit.get(name);
        if (selected == null) {
            return wildcards;
        }
        return selected.isEmpty() ? Set.of() : Set.of(selected);
    }

    public boolean contains(String owner, String name) {
        String selected = explicit.get(name);
        return selected == null ? wildcards.contains(owner) : selected.equals(owner);
    }

    public static boolean matches(MethodCallExpr call, String owner) {
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        if (unit == null || call.getScope().isPresent()) {
            return false;
        }
        StaticMemberImports imports = of(unit);
        String name = call.getNameAsString();
        if (!imports.contains(owner, name)) {
            return false;
        }
        Map<Node, Set<String>> declarations = imports.methods.get("StaticMemberImports", () -> methods(unit));
        Node child = call;
        Node scope = child.getParentNode().orElse(null);
        while (scope != null && scope != unit) {
            // Аргументы конструктора анонимного класса вычисляются во внешнем контексте.
            if (!(scope instanceof ObjectCreationExpr) || child instanceof BodyDeclaration<?>) {
                Set<String> local = declarations.get(scope);
                if (local != null && local.contains(name)) {
                    return false;
                }
            }
            if (scope instanceof TypeDeclaration<?> type && inherited(unit, type, name)) {
                return false;
            }
            child = scope;
            scope = scope.getParentNode().orElse(null);
        }
        return true;
    }

    private static Map<Node, Set<String>> methods(CompilationUnit unit) {
        Map<Node, Set<String>> result = new IdentityHashMap<>();
        unit.walk(MethodDeclaration.class, method -> method.getParentNode().ifPresent(owner ->
                result.computeIfAbsent(owner, ignored -> new HashSet<>()).add(method.getNameAsString())));
        return result;
    }

    private static boolean inherited(CompilationUnit unit, TypeDeclaration<?> type, String name) {
        if (!unit.containsData(ProjectDeclarations.KEY)) {
            return false;
        }
        for (TypeDeclaration<?> parent : unit.getData(ProjectDeclarations.KEY).ancestors(type)) {
            boolean contract = parent.isClassOrInterfaceDeclaration()
                    && parent.asClassOrInterfaceDeclaration().isInterface();
            for (MethodDeclaration method : parent.getMethodsByName(name)) {
                if (method.isPrivate() || contract && method.isStatic()) {
                    continue;
                }
                if (contract || method.isPublic() || method.isProtected()
                        || parent.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName)
                        .filter(TypeImports.of(unit).packageName()::equals).isPresent()) {
                    return true;
                }
            }
        }
        return false;
    }
}
