package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Привязка команды MyBatis к методу интерфейса. Само имя Mapper не доказывает обращение к БД. */
public final class MapperStatements {
    private static final String PACKAGE = "org.apache.ibatis.annotations.";
    private static final Set<String> COMMANDS = Set.of("Select", "Insert", "Update", "Delete",
            "SelectProvider", "InsertProvider", "UpdateProvider", "DeleteProvider");
    private final Map<MethodDeclaration, Command> annotations = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, Map<String, Command>> xml = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, List<ClassOrInterfaceDeclaration>> implementations = new IdentityHashMap<>();
    private final Set<String> names = new HashSet<>();

    public record Statement(String id, Command command) {
    }

    public record Command(Path file, int line, boolean conditional) {
        public Command asAlternative() {
            return new Command(file, line, true);
        }
    }

    public MapperStatements(ScanContext context, ProjectClasses classes) {
        Map<String, List<Statement>> files = collect(context.textFiles());
        Modules modules = Modules.of(context.sources());
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            if (!type.isInterface()) {
                continue;
            }
            SourceFile source = classes.fileOf(type);
            boolean bound = false;
            if (!files.isEmpty()) {
                for (Statement statement : files.getOrDefault(binaryName(type), List.of())) {
                    if (!modules.areSeparate(source.path(), statement.command().file())) {
                        xml.computeIfAbsent(type, key -> new HashMap<>()).merge(statement.id(),
                                statement.command(), MapperStatements::preferUnconditional);
                        names.add(statement.id());
                        bound = true;
                    }
                }
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (!abstractMethod(method)) {
                    continue;
                }
                for (AnnotationExpr annotation : method.getAnnotations()) {
                    if (command(annotation)) {
                        int line = annotation.getBegin().map(position -> position.line).orElse(1);
                        annotations.put(method, new Command(source.path(), line, false));
                        names.add(method.getNameAsString());
                        bound = true;
                        break;
                    }
                }
            }
            if (bound && !TestPaths.isTest(source.path())) {
                for (TypeDeclaration<?> parent : ProjectDeclarations.of(type).ancestors(type)) {
                    if (!modules.areSeparate(type, parent)) {
                        implementations.computeIfAbsent(parent, key -> new ArrayList<>()).add(type);
                    }
                }
            }
        }
        implementations.values().forEach(types -> types.sort(Comparator.comparing(MapperStatements::binaryName)));
    }

    public static Command preferUnconditional(Command first, Command second) {
        if (first.conditional() != second.conditional()) {
            return first.conditional() ? second : first;
        }
        return first.file().compareTo(second.file()) <= 0 ? first : second;
    }

    public static Map<String, List<Statement>> collect(List<TextFile> files) {
        Map<String, List<Statement>> result = new HashMap<>();
        for (TextFile file : files) {
            if (file.type() != TextFileType.MYBATIS_MAPPER || TestPaths.isTest(file.path())) {
                continue;
            }
            MapperTag root = MyBatisQueries.parse(file);
            if (root == null || root.attribute("namespace").isBlank()) {
                continue;
            }
            String namespace = root.attribute("namespace").strip();
            for (MapperTag tag : root.children()) {
                if (!MyBatisQueries.statement(tag)) {
                    continue;
                }
                String id = tag.attribute("id").strip();
                if (id.startsWith(namespace + ".")) {
                    id = id.substring(namespace.length() + 1);
                }
                if (!id.isEmpty() && !id.contains(".")) {
                    boolean conditional = !tag.attribute("databaseId").isBlank();
                    result.computeIfAbsent(namespace, key -> new ArrayList<>())
                            .add(new Statement(id, new Command(file.path(), tag.line(), conditional)));
                }
            }
        }
        return result;
    }

    /** В XML вложенные интерфейсы адресуются по бинарному имени, включая символ разделителя. */
    public static String binaryName(TypeDeclaration<?> type) {
        String name = type.getNameAsString();
        Node owner = type.getParentNode().orElse(null);
        while (owner instanceof TypeDeclaration<?> outer) {
            name = outer.getNameAsString() + "$" + name;
            owner = outer.getParentNode().orElse(null);
        }
        return type.findCompilationUnit().flatMap(unit -> unit.getPackageDeclaration())
                .map(pkg -> pkg.getNameAsString() + ".").orElse("") + name;
    }

    public static boolean abstractMethod(MethodDeclaration method) {
        return !method.isStatic() && !method.isPrivate() && method.getBody().isEmpty();
    }

    public static boolean command(AnnotationExpr annotation) {
        String simple = annotation.getName().getIdentifier();
        if (!COMMANDS.contains(simple)) {
            return false;
        }
        String written = annotation.getNameAsString();
        String qualified = PACKAGE + simple;
        return written.equals(qualified) || written.equals(simple) && LibraryTypes.imported(annotation, qualified, simple);
    }

    public boolean isEmpty() {
        return names.isEmpty();
    }

    public boolean candidate(String name) {
        return names.contains(name);
    }

    public Command direct(TypeDeclaration<?> receiver, MethodDeclaration method) {
        String name = method.getNameAsString();
        Command exact = xml.getOrDefault(receiver, Map.of()).get(name);
        if (exact != null) {
            return exact;
        }
        if (method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner && owner != receiver) {
            for (TypeDeclaration<?> parent : ProjectDeclarations.of(receiver).ancestors(receiver)) {
                Command inherited = xml.getOrDefault(parent, Map.of()).get(name);
                if (inherited != null && (owner == parent || ProjectDeclarations.of(parent).ancestors(parent)
                        .stream().anyMatch(ancestor -> ancestor == owner))) {
                    return inherited;
                }
            }
        }
        return annotations.get(method);
    }

    public Command resolve(TypeDeclaration<?> receiver, MethodDeclaration method) {
        if (!(receiver instanceof ClassOrInterfaceDeclaration type) || !type.isInterface() || !abstractMethod(method)) {
            return null;
        }
        Command direct = direct(type, method);
        if (direct != null) {
            return direct;
        }
        // У порта могут быть как MyBatis-адаптеры, так и обычные реализации.
        for (ClassOrInterfaceDeclaration child : implementations.getOrDefault(receiver, List.of())) {
            for (MethodDeclaration candidate : VisibleMethods.of(child, method.getNameAsString())) {
                if (!abstractMethod(candidate) || candidate != method && !MethodSignatures.overridesIn(candidate, method, child)) {
                    continue;
                }
                Command alternative = direct(child, candidate);
                if (alternative != null) {
                    return alternative.asAlternative();
                }
            }
        }
        return null;
    }
}
