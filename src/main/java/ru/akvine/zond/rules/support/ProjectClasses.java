package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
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
    private final Map<ClassOrInterfaceDeclaration, SourceFile> files = new HashMap<>();

    // Прямые наследники по классу-предку: составляются при первом вопросе о наследниках. Ключи сравниваются
    // по содержимому, как и предок с классом при поиске: у одинаковых копий класса общие наследники
    private Map<ClassOrInterfaceDeclaration, List<ClassOrInterfaceDeclaration>> children;

    private ProjectClasses() {
    }

    /**
     * Классы проекта нужны десяткам правил, а чтобы их собрать, приходится обойти все файлы. Поэтому для одного
     * и того же списка файлов они собираются один раз
     */
    public static ProjectClasses of(List<SourceFile> sourceFiles) {
        return CACHE.get(sourceFiles, ProjectClasses::collect);
    }

    private static ProjectClasses collect(List<SourceFile> sourceFiles) {
        ProjectClasses classes = new ProjectClasses();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                classes.bySimpleName.computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>()).add(type);
                classes.files.put(type, sourceFile);
                classes.register(type, sourceFile);
            }
            for (RecordDeclaration type : sourceFile.nodesOf(RecordDeclaration.class)) {
                classes.otherTypes.computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>()).add(type);
                classes.register(type, sourceFile);
            }
            for (EnumDeclaration type : sourceFile.nodesOf(EnumDeclaration.class)) {
                classes.otherTypes.computeIfAbsent(type.getNameAsString(), name -> new ArrayList<>()).add(type);
                classes.register(type, sourceFile);
            }
        }
        return classes;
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

        // Outer.Inner либо полное имя прямо в коде
        if (usage.getScope().isPresent()) {
            String qualified = usage.getScope().get().asString() + "." + simpleName;
            return only(candidates.stream()
                    .filter(candidate -> qualifiedName(candidate).equals(qualified)
                            || qualifiedName(candidate).endsWith("." + qualified))
                    .toList());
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
        Declared chosen = found.size() == 1 ? found.get(0) : nearest(found, usage);
        return chosen == null ? Optional.empty() : Optional.of(chosen.type());
    }

    // Ближе тот, у кого с файлом использования длиннее общее начало пути; при равенстве ответа нет
    private Declared nearest(List<Declared> found, CompilationUnit usage) {
        Optional<Path> file = usage.getStorage().map(CompilationUnit.Storage::getPath);
        if (file.isEmpty()) {
            return null;
        }
        Declared best = null;
        int bestLength = -1;
        boolean tie = false;
        for (Declared candidate : found) {
            int length = commonPrefix(file.get(), candidate.file());
            if (length > bestLength) {
                best = candidate;
                bestLength = length;
                tie = false;
            } else if (length == bestLength) {
                tie = true;
            }
        }
        return tie ? null : best;
    }

    private int commonPrefix(Path first, Path second) {
        int limit = Math.min(first.getNameCount(), second.getNameCount());
        int length = 0;
        while (length < limit && first.getName(length).equals(second.getName(length))) {
            length++;
        }
        return length;
    }

    private Optional<TypeDeclaration<?>> only(List<? extends TypeDeclaration<?>> found) {
        return found.size() == 1 ? Optional.of(found.get(0)) : Optional.empty();
    }

    private String qualifiedName(TypeDeclaration<?> type) {
        return type.getFullyQualifiedName().orElse(type.getNameAsString());
    }

    /**
     * @return true, если класс с таким простым именем объявлен в проекте, пусть даже не один
     */
    public boolean isDeclared(String simpleName) {
        return bySimpleName.containsKey(simpleName);
    }

    public List<ClassOrInterfaceDeclaration> all() {
        return bySimpleName.values().stream().flatMap(List::stream).toList();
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
        Set<ClassOrInterfaceDeclaration> seen = new HashSet<>();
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
        Set<ClassOrInterfaceDeclaration> seen = new HashSet<>(Set.of(type));
        Deque<ClassOrInterfaceDeclaration> queue = new ArrayDeque<>(List.of(type));
        while (!queue.isEmpty()) {
            ClassOrInterfaceDeclaration current = queue.removeFirst();
            for (ClassOrInterfaceDeclaration candidate : children().getOrDefault(current, List.of())) {
                if (seen.add(candidate)) {
                    found.add(candidate);
                    queue.add(candidate);
                }
            }
        }
        return found;
    }

    // Наследников спрашивают про каждый класс проекта: перебор всех классов на каждый вопрос - квадрат от их числа
    private synchronized Map<ClassOrInterfaceDeclaration, List<ClassOrInterfaceDeclaration>> children() {
        if (children == null) {
            children = new HashMap<>();
            for (ClassOrInterfaceDeclaration candidate : all()) {
                if (!candidate.isInterface()) {
                    parent(candidate).ifPresent(parent ->
                            children.computeIfAbsent(parent, key -> new ArrayList<>()).add(candidate));
                }
            }
        }
        return children;
    }

    /**
     * @return поля класса и его предков из проекта, кроме статических
     */
    public Properties properties(ClassOrInterfaceDeclaration type) {
        Map<String, FieldType> types = new LinkedHashMap<>();
        Set<ClassOrInterfaceDeclaration> seen = new HashSet<>();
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
