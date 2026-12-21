package ru.akvine.zond.loaders;

import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.symbolsolver.cache.GuavaCache;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.google.common.cache.CacheBuilder;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Откуда берутся типы при разрешении: JDK, библиотеки проекта (jar) и его собственные исходники.
 * Тип, которого нет ни в одном из источников, остается неразрешенным - правила в этом случае
 * возвращаются к проверке по именам.
 */
class ProjectTypeSolver {
    private static final String JAR_EXTENSION = ".jar";
    private static final String PACKAGE_SEPARATOR = "\\.";

    // Ошибку в одном источнике (битый jar, незнакомый синтаксис) не считаем причиной прекращать поиск в остальных.
    // Найденное запоминаем сами: встроенный кэш держит имена в WeakHashMap, а имя почти всегда собрано заново
    // и больше ничем не удерживается - запись пропадает при первой же сборке мусора, и поиск того же типа
    // снова идет по всем jar и всем корням исходников
    private final CombinedTypeSolver solver = new CombinedTypeSolver(
            CombinedTypeSolver.ExceptionHandlers.IGNORE_ALL,
            List.of(),
            GuavaCache.create(CacheBuilder.newBuilder().maximumSize(32_768).build()));
    private final List<Path> jars;
    private final LibraryTypes libraries;
    private final List<SpringPropertyMetadata.Archive> propertyArchives;
    private final List<Path> failures = new ArrayList<>();
    private final Set<Path> sourceRoots = new LinkedHashSet<>();

    /**
     * @param classpath jar-файлы и папки, в которых jar-файлы ищутся рекурсивно
     */
    public ProjectTypeSolver(List<Path> classpath) {
        this(classpath, new HashMap<>());
    }

    public ProjectTypeSolver(List<Path> classpath, Map<Path, LibraryTypes.Index> shared) {
        this(classpath, shared, List.of());
    }

    public ProjectTypeSolver(List<Path> classpath, Map<Path, LibraryTypes.Index> shared, List<Path> exported) {
        // Только классы JDK: классы самого zond и его зависимостей к проверяемому проекту отношения не имеют
        solver.add(new ReflectionTypeSolver());
        List<Path> entries = findJars(classpath);
        entries.addAll(exported);
        jars = entries.stream().distinct().toList();
        List<LibraryTypes.Index> indexes = new ArrayList<>();
        for (Path jar : jars) {
            try {
                LibraryTypes.Index index = shared.get(jar);
                if (index == null) {
                    index = new LibraryTypes.Index(jar);
                    shared.put(jar, index);
                }
                indexes.add(index);
            } catch (IOException | RuntimeException exception) {
                failures.add(jar);
                System.err.println("Не удалось прочитать библиотеку " + jar + ": " + exception.getMessage());
            }
        }
        propertyArchives = indexes.stream().flatMap(index -> index.springMetadata().stream()).toList();
        libraries = new LibraryTypes(indexes);
        if (!indexes.isEmpty()) {
            solver.add(libraries);
        }
    }

    public List<Path> jars() { return List.copyOf(jars); }

    public SpringPropertyMetadata properties(Set<Path> estimated, Set<Path> explicit) {
        return new SpringPropertyMetadata(propertyArchives.stream()
                .filter(archive -> !estimated.contains(archive.file()) || explicit.contains(archive.file()))
                .toList());
    }

    public List<Path> failedLibraries() {
        return List.copyOf(failures);
    }

    /** Порядок библиотек совпадает с порядком поиска в CombinedTypeSolver. */
    public Optional<Path> jarForClass(String qualifiedName) {
        return libraries.jarForClass(qualifiedName);
    }

    public TypeSolver solver() {
        return solver;
    }

    /**
     * Подключает исходники проекта. Корни (src/main/java и подобные) заранее неизвестны, поэтому
     * вычисляются по разобранным файлам: путь к файлу минус каталоги его пакета.
     */
    public void addSources(List<SourceFile> sources, ParserConfiguration configuration) {
        SourceTree tree = new SourceTree(sources, configuration);
        for (SourceFile source : sources) {
            sourceRoot(source)
                    .filter(sourceRoots::add)
                    .ifPresent(root -> solver.add(new SourceRootTypeSolver(root, tree)));
        }
    }

    // ru.akvine.zond в .../src/main/java/ru/akvine/zond/Foo.java -> .../src/main/java
    private Optional<Path> sourceRoot(SourceFile source) {
        Path directory = source.path().toAbsolutePath().normalize().getParent();
        if (directory == null) {
            return Optional.empty();
        }

        CompilationUnit unit = source.unit();
        String packageName = unit.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
        if (packageName.isEmpty()) {
            return Optional.of(directory);
        }

        String[] parts = packageName.split(PACKAGE_SEPARATOR);
        for (int index = parts.length - 1; index >= 0; index--) {
            // Каталоги не совпадают с пакетом - по такому файлу корень не определить
            if (directory == null || directory.getFileName() == null
                    || !directory.getFileName().toString().equals(parts[index])) {
                return Optional.empty();
            }
            directory = directory.getParent();
        }
        return Optional.ofNullable(directory);
    }

    private List<Path> findJars(List<Path> classpath) {
        List<Path> jars = new ArrayList<>();
        for (Path entry : classpath) {
            if (Files.isDirectory(entry)) {
                try (Stream<Path> paths = Files.walk(entry)) {
                    paths.filter(Files::isRegularFile).filter(this::isJar).sorted().forEach(jars::add);
                } catch (IOException | RuntimeException exception) {
                    failures.add(entry);
                    System.err.println("Не удалось прочитать папку с библиотеками " + entry
                            + ": " + exception.getMessage());
                }
            } else if (Files.isRegularFile(entry) && isJar(entry)) {
                jars.add(entry);
            } else {
                failures.add(entry);
                System.err.println("Библиотека не найдена: " + entry);
            }
        }
        return jars;
    }

    private boolean isJar(Path file) {
        return file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(JAR_EXTENSION);
    }
}
