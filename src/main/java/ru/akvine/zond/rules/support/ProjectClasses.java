package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Классы проекта по простым именам: по ним правила находят объявление типа, его предков, наследников и поля.
 * Имя, которое в проекте носят несколько классов, считается неизвестным - угадывать между ними нельзя.
 */
public final class ProjectClasses {
    private static final String OBJECT = "Object";

    /**
     * Поля класса вместе с полями предков
     *
     * @param types    имя поля -> объявленный тип поля
     * @param complete false, если часть предков лежит вне проекта: тогда полей может быть больше, чем видно
     */
    public record Properties(Map<String, FieldType> types, boolean complete) {

        public boolean has(String name) {
            return types.containsKey(name);
        }
    }

    /**
     * Тип поля: простое имя и, для коллекций, имя типа элемента
     */
    public record FieldType(String name, String elementName) {
    }

    // Классы последнего проекта: список файлов у всех правил одного сканирования один и тот же
    private static final PerSources<ProjectClasses> CACHE = new PerSources<>();

    private final Map<String, List<ClassOrInterfaceDeclaration>> bySimpleName = new HashMap<>();
    // Простые имена записей (record), перечислений и аннотаций: класс с таким же именем уже не единственный
    private final Map<String, List<TypeDeclaration<?>>> otherTypes = new HashMap<>();
    // Все типы проекта по полному имени вместе с файлом: в проекте из нескольких модулей одно и то же полное
    // имя может встретиться не раз, и запись Person одного модуля нельзя подменить классом Person другого
    private final Map<String, List<Declared>> byQualifiedName = new HashMap<>();

    private record Declared(TypeDeclaration<?> type, Path file) {
    }
    private final Map<ClassOrInterfaceDeclaration, SourceFile> files = new IdentityHashMap<>();
    private final List<ClassOrInterfaceDeclaration> all;
    private final ProjectHierarchy hierarchy;

    /**
     * Классы проекта нужны десяткам правил, а чтобы их собрать, приходится обойти все файлы. Поэтому для одного
     * и того же списка файлов они собираются один раз
     */
    public static ProjectClasses of(List<SourceFile> sourceFiles) {
        return CACHE.get(sourceFiles, ProjectClasses::new);
    }

    private ProjectClasses(List<SourceFile> sourceFiles) {
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                bySimpleName.computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>()).add(type);
                files.put(type, sourceFile);
                register(type, sourceFile);
            }
            for (RecordDeclaration type : sourceFile.nodesOf(RecordDeclaration.class)) {
                otherTypes.computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>()).add(type);
                register(type, sourceFile);
            }
            for (EnumDeclaration type : sourceFile.nodesOf(EnumDeclaration.class)) {
                otherTypes.computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>()).add(type);
                register(type, sourceFile);
            }
        }
        all = bySimpleName.values().stream().flatMap(List::stream).toList();
        hierarchy = new ProjectHierarchy(this, sourceFiles);
    }

    public ProjectHierarchy hierarchy() {
        return hierarchy;
    }

    private void register(TypeDeclaration<?> type, SourceFile sourceFile) {
        String name = type.getFullyQualifiedName().orElse(type.getNameAsString());
        byQualifiedName.computeIfAbsent(name, key -> new ArrayList<>()).add(new Declared(type, sourceFile.path()));
    }

    /**
     * @return класс с таким простым именем, если он в проекте один; когда имя носит еще и запись (record) либо
     * перечисление, неясно, о ком речь, и ответа нет
     */
    public Optional<ClassOrInterfaceDeclaration> find(String simpleName) {
        List<ClassOrInterfaceDeclaration> found = bySimpleName.getOrDefault(simpleName, List.of());
        return found.size() == 1 && !otherTypes.containsKey(simpleName) ? Optional.of(found.get(0)) : Optional.empty();
    }

    /**
     * Класс проекта, на который ссылается тип в коде. В отличие от поиска по простому имени учитывает импорты
     * и пакет файла: одноименные классы проекта различаются, а класс библиотеки не подменяется классом проекта
     * с таким же именем.
     *
     * @return пусто, если тип объявлен вне проекта либо понять, какой из классов имеется в виду, нельзя
     */
    public Optional<ClassOrInterfaceDeclaration> resolve(ClassOrInterfaceType usage) {
        if (!bySimpleName.containsKey(usage.getNameAsString())) {
            return Optional.empty();
        }
        return resolveType(usage).filter(TypeDeclaration::isClassOrInterfaceDeclaration)
                .map(TypeDeclaration::asClassOrInterfaceDeclaration);
    }

    /** Применяет те же правила выбора модуля и импорта к классам, записям и перечислениям. */
    public Optional<TypeDeclaration<?>> resolveType(ClassOrInterfaceType usage) {
        String simpleName = usage.getNameAsString();
        List<? extends TypeDeclaration<?>> candidates = candidates(simpleName);
        Optional<CompilationUnit> unit = usage.findCompilationUnit();
        if (candidates.isEmpty() || unit.isEmpty()) {
            return only(candidates);
        }

        if (usage.getScope().isPresent()) {
            String qualified = usage.getNameWithScope();
            if (byQualifiedName.containsKey(qualified)) {
                return declared(qualified, unit.get());
            }
            Optional<TypeDeclaration<?>> outer = resolveType(usage.getScope().get());
            if (outer.isPresent()) {
                return only(candidates.stream()
                        .filter(candidate -> candidate.getParentNode().orElse(null) == outer.get()).toList());
            }
            return Optional.empty();
        }
        if (candidates.size() > 1) {
            Optional<TypeDeclaration<?>> local = ProjectDeclarations.lexical(simpleName, usage);
            if (local.isPresent() && candidates.stream().anyMatch(type -> type == local.get())) {
                return local;
            }
        }

        // import ru.shop.dto.Order: имя задано однозначно, и если такого класса в проекте нет - он из библиотеки
        Optional<String> imported = unit.get().getImports().stream()
                .filter(declaration -> !declaration.isAsterisk() && !declaration.isStatic())
                .map(declaration -> declaration.getNameAsString())
                .filter(name -> name.equals(simpleName) || name.endsWith("." + simpleName))
                .findFirst();
        if (imported.isPresent()) {
            return declared(imported.get(), unit.get());
        }

        // Класс того же пакета
        String ownPackage = unit.get().getPackageDeclaration().map(declaration -> declaration.getNameAsString() + ".").orElse("");
        if (byQualifiedName.containsKey(ownPackage + simpleName)) {
            return declared(ownPackage + simpleName, unit.get());
        }
        // Вложенный класс из того же файла
        Optional<TypeDeclaration<?>> nested = only(candidates.stream()
                .filter(candidate -> candidate.findCompilationUnit().filter(found -> found == unit.get()).isPresent())
                .toList());
        if (nested.isPresent()) {
            return nested;
        }
        Optional<TypeDeclaration<?>> inherited = ProjectDeclarations.of(usage).inheritedMember(simpleName, usage);
        if (inherited.isPresent() && candidates.stream().anyMatch(type -> type == inherited.get())) {
            return inherited;
        }
        // import ru.shop.dto.*
        List<String> wildcards = unit.get().getImports().stream()
                .filter(declaration -> declaration.isAsterisk() && !declaration.isStatic())
                .map(declaration -> declaration.getNameAsString() + "." + simpleName)
                .filter(byQualifiedName::containsKey)
                .toList();
        return wildcards.size() == 1 ? declared(wildcards.get(0), unit.get()) : Optional.empty();
    }

    private List<? extends TypeDeclaration<?>> candidates(String name) {
        List<ClassOrInterfaceDeclaration> classes = bySimpleName.getOrDefault(name, List.of());
        List<TypeDeclaration<?>> others = otherTypes.getOrDefault(name, List.of());
        if (classes.isEmpty()) {
            return others;
        }
        if (others.isEmpty()) {
            return classes;
        }
        List<TypeDeclaration<?>> combined = new ArrayList<>(classes);
        combined.addAll(others);
        return combined;
    }

    // При одинаковых именах в нескольких модулях выбираем ближайший к месту использования файл.
    private Optional<TypeDeclaration<?>> declared(String qualifiedName, CompilationUnit usage) {
        List<Declared> found = byQualifiedName.getOrDefault(qualifiedName, List.of());
        if (found.size() == 1) {
            return Optional.of(found.getFirst().type());
        }
        return ProjectDeclarations.nearest(found, usage, Declared::file).map(Declared::type);
    }

    private Optional<TypeDeclaration<?>> only(List<? extends TypeDeclaration<?>> found) {
        return found.size() == 1 ? Optional.of(found.get(0)) : Optional.empty();
    }

    /**
     * @return true, если класс с таким простым именем объявлен в проекте, пусть даже не один
     */
    public boolean isDeclared(String simpleName) {
        return bySimpleName.containsKey(simpleName);
    }

    public List<ClassOrInterfaceDeclaration> all() {
        return all;
    }

    public SourceFile fileOf(ClassOrInterfaceDeclaration type) {
        return files.get(type);
    }

    /**
     * @return класс-предок из проекта либо пусто: предка нет или он лежит вне проекта
     */
    public Optional<ClassOrInterfaceDeclaration> parent(ClassOrInterfaceDeclaration type) {
        return type.getExtendedTypes().stream()
                .findFirst()
                .flatMap(this::resolve)
                .filter(parent -> !parent.isInterface());
    }

    /**
     * @return true, если у класса есть предок, которого в проекте нет: о его полях и методах ничего не известно
     */
    public boolean hasUnknownAncestor(ClassOrInterfaceDeclaration type) {
        Set<ClassOrInterfaceDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassOrInterfaceDeclaration current = type;
        while (current != null && seen.add(current)) {
            if (current.isInterface() || current.getExtendedTypes().isEmpty()) {
                return false;
            }
            ClassOrInterfaceType extended = current.getExtendedTypes().get(0);
            if (OBJECT.equals(extended.getNameAsString())) {
                return false;
            }
            Optional<ClassOrInterfaceDeclaration> parent = resolve(extended);
            if (parent.isEmpty()) {
                return true;
            }
            current = parent.get();
        }
        return false;
    }

    /**
     * @return все наследники класса в проекте, прямые и через несколько уровней
     */
    public List<ClassOrInterfaceDeclaration> subclasses(ClassOrInterfaceDeclaration type) {
        List<ClassOrInterfaceDeclaration> found = new ArrayList<>();
        if (type.isInterface()) {
            return found;
        }
        Set<ClassOrInterfaceDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(type);
        Deque<ClassOrInterfaceDeclaration> queue = new ArrayDeque<>(List.of(type));
        while (!queue.isEmpty()) {
            for (TypeDeclaration<?> child : hierarchy.children(queue.removeFirst())) {
                if (child instanceof ClassOrInterfaceDeclaration candidate && !candidate.isInterface()
                        && seen.add(candidate)) {
                    found.add(candidate);
                    queue.add(candidate);
                }
            }
        }
        return found;
    }

    /**
     * @return поля класса и его предков из проекта, кроме статических
     */
    public Properties properties(ClassOrInterfaceDeclaration type) {
        Map<String, FieldType> types = new LinkedHashMap<>();
        Set<ClassOrInterfaceDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassOrInterfaceDeclaration current = type;
        while (current != null && seen.add(current)) {
            for (FieldDeclaration field : current.getFields()) {
                if (field.isStatic()) {
                    continue;
                }
                for (VariableDeclarator variable : field.getVariables()) {
                    types.putIfAbsent(variable.getNameAsString(), typeOf(variable));
                }
            }
            current = parent(current).orElse(null);
        }
        return new Properties(types, !hasUnknownAncestor(type));
    }

    // List<OrderItem> -> List и OrderItem; Customer -> Customer и null
    private FieldType typeOf(VariableDeclarator variable) {
        if (!variable.getType().isClassOrInterfaceType()) {
            return new FieldType(variable.getType().asString(), null);
        }
        ClassOrInterfaceType type = variable.getType().asClassOrInterfaceType();
        String element = type.getTypeArguments()
                .filter(arguments -> !arguments.isEmpty())
                .map(arguments -> arguments.get(arguments.size() - 1))
                .filter(argument -> argument.isClassOrInterfaceType())
                .map(argument -> argument.asClassOrInterfaceType().getNameAsString())
                .orElse(null);
        return new FieldType(type.getNameAsString(), element);
    }
}
