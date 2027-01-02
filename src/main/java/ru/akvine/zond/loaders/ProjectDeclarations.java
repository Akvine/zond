package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithExtends;
import com.github.javaparser.ast.nodeTypes.NodeWithImplements;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Объявления типов проекта по простому имени. По записи в коде находит то, на что она указывает, без решателя
 * типов: составную аннотацию ({@code @UseCase} несет {@code @Component}), предка класса, реализованный интерфейс.
 * <p>
 * Имя сопоставляется с объявлением строго: тот же файл, тот же пакет либо импорт. Одноименный тип другого
 * модуля, до которого из файла не дотянуться, не подходит.
 */
public final class ProjectDeclarations {
    /**
     * Общий для всех файлов проекта указатель: загрузчик прикрепляет его к каждому файлу
     */
    public static final DataKey<ProjectDeclarations> KEY = new DataKey<>() {
    };

    // Свойства самого объявления аннотации: на помеченный ею код они не переходят
    private static final Set<String> SELF_ONLY = Set.of(
            "Target", "Retention", "Documented", "Inherited", "Repeatable", "Deprecated", "SuppressWarnings",
            "Generated", "FunctionalInterface", "API", "Beta", "Experimental", "Incubating", "Internal");
    // @A несет @B, @B несет @C: глубже составные аннотации не пишут, а предел защищает от замкнутой цепочки
    private static final int MAX_META_DEPTH = 4;
    private static final int MAX_ANCESTORS = 30;
    private static final String PACKAGE_SEPARATOR = ".";

    private final Map<String, List<Declaration>> byName = new HashMap<>();
    private final Set<String> annotationNames = new HashSet<>();
    private final Map<AnnotationDeclaration, List<AnnotationExpr>> metaAnnotations = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, List<TypeDeclaration<?>>> knownAncestors = new IdentityHashMap<>();

    private ProjectDeclarations() {
    }

    public static ProjectDeclarations of(List<CompilationUnit> units) {
        units.forEach(TypeImports::install);
        return ofDeclarations(collect(units));
    }

    /** Одна выборка в порядке исходников для поиска объявлений и их наследников. */
    public static List<Declaration> collect(List<CompilationUnit> units) {
        List<Declaration> types = new ArrayList<>(units.size());
        for (CompilationUnit unit : units) {
            unit.walk(TypeDeclaration.class, type -> types.add(Declaration.of(unit, type)));
        }
        return types;
    }

    public static ProjectDeclarations ofDeclarations(List<Declaration> types) {
        ProjectDeclarations declarations = new ProjectDeclarations();
        for (Declaration declaration : types) {
            TypeDeclaration<?> type = declaration.type();
            String simpleName = type.getNameAsString();
            declarations.byName.computeIfAbsent(simpleName, name -> new ArrayList<>(1)).add(declaration);
            if (type instanceof AnnotationDeclaration) {
                declarations.annotationNames.add(simpleName);
            }
        }
        return declarations;
    }

    /**
     * @return указатель проекта, к которому относится узел; если файл разобран отдельно (без загрузчика) -
     * указатель по самому файлу
     */
    public static ProjectDeclarations of(Node node) {
        Optional<CompilationUnit> found = node.findCompilationUnit();
        if (found.isEmpty()) {
            return new ProjectDeclarations();
        }
        CompilationUnit unit = found.get();
        if (unit.containsData(KEY)) {
            return unit.getData(KEY);
        }
        synchronized (unit) {
            if (!unit.containsData(KEY)) {
                unit.setData(KEY, of(List.of(unit)));
            }
            return unit.getData(KEY);
        }
    }

    /**
     * @return true, если в проекте объявлена аннотация с таким простым именем
     */
    public boolean declaresAnnotation(String simpleName) {
        return annotationNames.contains(simpleName);
    }

    public boolean declaresIn(CompilationUnit unit, String simpleName) {
        for (Declaration declaration : byName.getOrDefault(simpleName, List.of())) {
            if (declaration.unit() == unit) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param name  имя, как оно записано в коде: простое, с внешним классом либо полное
     * @param usage место, где оно записано
     * @return объявление, на которое имя указывает из этого места
     */
    public Optional<TypeDeclaration<?>> find(String name, Node usage) {
        String simpleName = name.substring(name.lastIndexOf(PACKAGE_SEPARATOR) + 1);
        List<Declaration> candidates = byName.getOrDefault(simpleName, List.of());
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        CompilationUnit unit = usage.findCompilationUnit().orElse(null);
        if (unit == null) {
            return Optional.empty();
        }
        TypeImports imports = TypeImports.of(unit);
        int separator = name.indexOf(PACKAGE_SEPARATOR);
        if (separator < 0 && candidates.size() > 1) {
            Optional<TypeDeclaration<?>> nested = lexical(simpleName, usage);
            if (nested.isPresent() && candidates.stream().anyMatch(candidate -> candidate.type() == nested.get())) {
                return nested;
            }
        }
        Declaration best = null;
        List<Declaration> peers = null;
        int bestRank = Integer.MAX_VALUE;
        for (Declaration candidate : candidates) {
            int rank = candidate.rank(name, separator, unit, imports);
            if (rank < bestRank) {
                best = candidate;
                peers = null;
                bestRank = rank;
            } else if (rank == bestRank && best != null && best.type() != candidate.type()) {
                if (peers == null) {
                    peers = new ArrayList<>();
                    peers.add(best);
                }
                peers.add(candidate);
            }
        }
        if (peers == null) {
            return Optional.ofNullable(best).map(Declaration::type);
        }
        String qualifiedName = peers.getFirst().qualifiedName();
        if (qualifiedName.isEmpty() || peers.stream().anyMatch(peer -> !qualifiedName.equals(peer.qualifiedName()))) {
            return Optional.empty();
        }
        // У фрагментов без путей нет модулей. Для копий одного полного имени сохраняем порядок входных файлов.
        if (unit.getStorage().isEmpty()) {
            return Optional.of(peers.getFirst().type());
        }
        return nearest(peers, unit, peer -> peer.unit().getStorage().map(CompilationUnit.Storage::getPath).orElse(null))
                .map(Declaration::type);
    }

    /** Совпадение имени в нескольких модулях требует единственного ближайшего исходника. */
    public static <T> Optional<T> nearest(List<T> candidates, CompilationUnit usage, Function<T, Path> file) {
        Path path = usage.getStorage().map(CompilationUnit.Storage::getPath).orElse(null);
        if (path == null) {
            return Optional.empty();
        }
        T best = null;
        int bestLength = -1;
        for (T candidate : candidates) {
            Path other = file.apply(candidate);
            if (other == null) {
                return Optional.empty();
            }
            int length = 0;
            int limit = Math.min(path.getNameCount(), other.getNameCount());
            while (length < limit && path.getName(length).equals(other.getName(length))) {
                length++;
            }
            if (length > bestLength) {
                best = candidate;
                bestLength = length;
            } else if (length == bestLength) {
                best = null;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Вложенное имя ищем от ближайшего окружающего типа. Соседние классы могут объявлять свои Port и Client. */
    public static Optional<TypeDeclaration<?>> lexical(String simpleName, Node usage) {
        Node current = usage;
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type) {
                if (type.getNameAsString().equals(simpleName)) {
                    return Optional.of(type);
                }
                for (Node member : type.getMembers()) {
                    if (member instanceof TypeDeclaration<?> child && child.getNameAsString().equals(simpleName)) {
                        return Optional.of(child);
                    }
                }
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /**
     * @return объявление аннотации, если она объявлена в проекте
     */
    public Optional<AnnotationDeclaration> annotation(AnnotationExpr usage) {
        if (!annotationNames.contains(usage.getName().getIdentifier())) {
            return Optional.empty();
        }
        String name = usage.getNameAsString();
        Optional<TypeDeclaration<?>> declared = find(name, usage);
        if (declared.isPresent() || usage.getName().getQualifier().isPresent()) {
            return declared.filter(AnnotationDeclaration.class::isInstance).map(AnnotationDeclaration.class::cast);
        }
        return inheritedMember(name, usage).filter(AnnotationDeclaration.class::isInstance)
                .map(AnnotationDeclaration.class::cast);
    }

    /** Вложенное имя может быть унаследовано как самим классом, так и внешним классом. */
    public Optional<TypeDeclaration<?>> inheritedMember(String name, Node usage) {
        List<Declaration> candidates = byName.getOrDefault(name, List.of());
        if (candidates.isEmpty() || candidates.stream().noneMatch(candidate ->
                candidate.type().getParentNode().orElse(null) instanceof TypeDeclaration<?>)) {
            return Optional.empty();
        }
        for (Node node = usage.getParentNode().orElse(null); node != null; node = node.getParentNode().orElse(null)) {
            // В заголовке implements ещё не видны собственные унаследованные типы.
            if (!(node instanceof TypeDeclaration<?> scope) || usage.getParentNode().orElse(null) == scope) {
                continue;
            }
            TypeDeclaration<?> inherited = null;
            Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            List<TypeDeclaration<?>> queue = new ArrayList<>();
            queue.add(scope);
            for (int i = 0; i < queue.size() && i < MAX_ANCESTORS; i++) {
                TypeDeclaration<?> current = queue.get(i);
                if (!seen.add(current)) {
                    continue;
                }
                if (current != scope) {
                    for (Declaration candidate : candidates) {
                        if (candidate.type().getParentNode().orElse(null) == current) {
                            if (inherited != null || !visibleMember(current, candidate.type(), scope)) {
                                return Optional.empty();
                            }
                            inherited = candidate.type();
                        }
                    }
                }
                // Пока строится карта предков, рекурсивно обращаться к ней самой нельзя.
                for (ClassOrInterfaceType parent : declaredParents(current)) {
                    find(parent.getNameWithScope(), current).ifPresent(queue::add);
                }
            }
            if (queue.size() > MAX_ANCESTORS) {
                return Optional.empty();
            }
            if (inherited != null) {
                return Optional.of(inherited);
            }
        }
        return Optional.empty();
    }

    public Optional<TypeDeclaration<?>> writtenType(ClassOrInterfaceType type) {
        Optional<TypeDeclaration<?>> declared = find(type.getNameWithScope(), type);
        return declared.isPresent() || type.getScope().isPresent() ? declared : inheritedMember(type.getNameAsString(), type);
    }

    private static boolean visibleMember(TypeDeclaration<?> parent, TypeDeclaration<?> member,
                                          TypeDeclaration<?> child) {
        if (member.isPrivate()) {
            return false;
        }
        if (member.isPublic() || member.isProtected() || parent.isAnnotationDeclaration()
                || parent.isClassOrInterfaceDeclaration() && parent.asClassOrInterfaceDeclaration().isInterface()) {
            return true;
        }
        return parent.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName)
                .equals(child.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName));
    }

    /**
     * @return аннотации, которые несет составная аннотация проекта, вместе с теми, что несут они сами:
     * {@code @TransactionalService} -> {@code @Service}, {@code @Transactional(readOnly = true)}. Для аннотации
     * из библиотеки - пусто: ее объявления в исходниках нет
     */
    public List<AnnotationExpr> metaAnnotations(AnnotationExpr usage) {
        Optional<AnnotationDeclaration> declaration = annotation(usage);
        if (declaration.isEmpty()) {
            return List.of();
        }
        synchronized (metaAnnotations) {
            List<AnnotationExpr> known = metaAnnotations.get(declaration.get());
            if (known == null) {
                known = new ArrayList<>();
                collectMeta(declaration.get(), MAX_META_DEPTH, Collections.newSetFromMap(new IdentityHashMap<>()), known);
                metaAnnotations.put(declaration.get(), List.copyOf(known));
            }
            return known;
        }
    }

    /**
     * @return предки типа, объявленные в проекте: классы из extends и интерфейсы из implements, вплоть до корня
     */
    public List<TypeDeclaration<?>> ancestors(TypeDeclaration<?> type) {
        synchronized (knownAncestors) {
            return knownAncestors.computeIfAbsent(type, this::findAncestors);
        }
    }

    private List<TypeDeclaration<?>> findAncestors(TypeDeclaration<?> type) {
        List<TypeDeclaration<?>> ancestors = new ArrayList<>();
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(type);
        List<TypeDeclaration<?>> queue = new ArrayList<>(parents(type));
        for (int index = 0; index < queue.size() && ancestors.size() < MAX_ANCESTORS; index++) {
            TypeDeclaration<?> parent = queue.get(index);
            if (seen.add(parent)) {
                ancestors.add(parent);
                queue.addAll(parents(parent));
            }
        }
        return List.copyOf(ancestors);
    }

    /**
     * @return типы проекта, записанные у этого типа в extends и implements
     */
    public List<TypeDeclaration<?>> parents(TypeDeclaration<?> type) {
        List<TypeDeclaration<?>> parents = new ArrayList<>();
        for (ClassOrInterfaceType parent : declaredParents(type)) {
            writtenType(parent).ifPresent(parents::add);
        }
        return parents;
    }

    public static List<ClassOrInterfaceType> declaredParents(TypeDeclaration<?> type) {
        List<ClassOrInterfaceType> written = new ArrayList<>();
        if (type instanceof NodeWithExtends<?> withExtends) {
            written.addAll(withExtends.getExtendedTypes());
        }
        if (type instanceof NodeWithImplements<?> withImplements) {
            written.addAll(withImplements.getImplementedTypes());
        }
        return written;
    }

    private void collectMeta(AnnotationDeclaration declaration, int depth, Set<AnnotationDeclaration> visited,
                             List<AnnotationExpr> result) {
        if (depth == 0 || !visited.add(declaration)) {
            return;
        }
        for (AnnotationExpr meta : declaration.getAnnotations()) {
            if (SELF_ONLY.contains(meta.getName().getIdentifier())) {
                continue;
            }
            result.add(meta);
            annotation(meta).ifPresent(nested -> collectMeta(nested, depth - 1, visited, result));
        }
    }

    /** Полное имя и владелец неизменны в рамках проверки. Вычисляем их один раз при загрузке. */
    public record Declaration(TypeDeclaration<?> type, CompilationUnit unit, String qualifiedName, String owner) {
        public static Declaration of(CompilationUnit unit, TypeDeclaration<?> type) {
            String qualified = type.getFullyQualifiedName().orElse("");
            int lastDot = qualified.lastIndexOf(PACKAGE_SEPARATOR);
            return new Declaration(type, unit, qualified, lastDot < 0 ? "" : qualified.substring(0, lastDot));
        }

        /** Чем меньше число, тем точнее имя указывает на объявление. */
        public int rank(String name, int firstDot, CompilationUnit usage, TypeImports imports) {
            // Локальный класс внутри метода виден только в своём файле.
            if (qualifiedName.isEmpty()) {
                return unit == usage ? 1 : Integer.MAX_VALUE;
            }
            if (firstDot >= 0) {
                if (qualifiedName.equals(name)) {
                    return 0;
                }
                if (!qualifiedName.endsWith(PACKAGE_SEPARATOR + name)) {
                    return Integer.MAX_VALUE;
                }
            }
            if (unit == usage) {
                return 1;
            }
            if (firstDot < 0) {
                return importRank(qualifiedName, owner, imports);
            }
            // Для Outer.Inner ищем импорт внешнего класса Outer либо его пакета.
            int start = qualifiedName.length() - name.length();
            return importRank(qualifiedName.substring(0, start + firstDot), qualifiedName.substring(0, start - 1), imports);
        }

        public static int importRank(String imported, String owner, TypeImports imports) {
            if (imports.explicit().contains(imported)) {
                return 2;
            }
            if (imports.packageName().equals(owner)) {
                return 3;
            }
            return imports.wildcards().contains(owner) ? 4 : Integer.MAX_VALUE;
        }
    }
}
