package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.support.Types;

@Component
public class FileSystemSourceLoader implements SourceLoader {
    /**
     * Решатель типов, с которым разобран файл: по нему правила находят класс по его имени
     */
    public static final DataKey<TypeSolver> TYPE_SOLVER = new DataKey<>() {};

    private static final String JAVA_EXTENSION = ".java";
    private static final Set<String> BUILD_DIRECTORIES = Set.of("build", "target", "out");
    private final IncrementalJava cache = new IncrementalJava();

    @Value("${zond.scan.incremental:true}")
    private boolean incremental = true;

    public long cacheHits() {
        return cache.hits();
    }

    @Override
    public LoadResult load(Path root, Predicate<Path> included, List<Path> classpath, int threads) {
        if (!Files.exists(root)) {
            throw new IllegalArgumentException("Путь не существует: " + root);
        }

        // Разрешение типов ленивое: деревья получают ссылку на решатель, а считается тип только когда его спросит
        // правило
        ProjectTypeSolver typeSolver = new ProjectTypeSolver(classpath);
        LoadResult loaded = parseFiles(findJavaFiles(root, included), typeSolver.solver(), threads);
        List<SourceFile> sources = loaded.sources();
        List<Path> copies = GeneratedImplementations.merge(root, sources);
        copies.addAll(separateCopies(root, sources));
        attachIndexes(sources, typeSolver);

        // Файлы, которые решатель разбирает сам, тоже должны уметь разрешать свои типы
        typeSolver.addSources(sources, configuration().setSymbolResolver(new JavaSymbolSolver(typeSolver.solver())));
        return new LoadResult(sources, loaded.failedFiles(), copies, typeSolver.failedLibraries());
    }

    public LoadResult parseFiles(List<Path> files, TypeSolver solver, int threads) {
        ParserConfiguration configuration = configuration();
        Set<Path> reusable = incremental ? cache.plan(files) : Set.of();
        SourceBatchParser batch = new SourceBatchParser(() -> {
            JavaParser parser = new JavaParser(configuration);
            return file -> parse(file, parser, solver, reusable.contains(file));
        });
        return batch.parse(files, threads);
    }

    public void attachIndexes(List<SourceFile> sources, ProjectTypeSolver typeSolver) {
        List<CompilationUnit> parsed = sources.stream().map(SourceFile::unit).toList();
        List<ProjectDeclarations.Declaration> types = ProjectDeclarations.collect(parsed);
        ProjectSubtypes subtypes = ProjectSubtypes.ofDeclarations(types);
        ProjectDeclarations declarations = ProjectDeclarations.ofDeclarations(types);
        Types.shareHierarchies(parsed);
        List<Path> jars = typeSolver.jars();
        BytecodeContracts bytecode = jars.isEmpty() ? null : new BytecodeContracts(typeSolver::jarForClass);
        sources.forEach(source -> {
            TypeImports.install(source.unit());
            if (bytecode != null) {
                source.unit().setData(BytecodeContracts.KEY, bytecode);
            }
            source.unit().setData(ProjectSubtypes.KEY, subtypes);
            source.unit().setData(ProjectDeclarations.KEY, declarations);
        });
    }

    // У Spotless внутри build ещё раз встречается src/main/java. В индексе не должно
    // появиться две реализации одного класса лишь из-за запуска форматтера.
    public static List<Path> separateCopies(Path root, List<SourceFile> sources) {
        if (sources.size() < 2) {
            return List.of();
        }
        Map<Path, CompilationUnit> originals = new HashMap<>(sources.size());
        for (SourceFile source : sources) {
            originals.put(root.relativize(source.path()), source.unit());
        }
        List<Path> copies = new ArrayList<>();
        sources.removeIf(source -> {
            Path relative = root.relativize(source.path());
            int build = -1;
            boolean formatter = false;
            for (int i = 0; i < relative.getNameCount() - 1; i++) {
                String part = relative.getName(i).toString();
                if (part.equals("src")) {
                    if (build < 0) {
                        return false;
                    }
                    Path suffix = relative.subpath(i, relative.getNameCount());
                    Path original =
                            build == 0 ? suffix : relative.subpath(0, build).resolve(suffix);
                    CompilationUnit unit = originals.get(original);
                    if (unit == null || !sameDeclarations(unit, source.unit())) {
                        return false;
                    }
                    if (!formatter && !unit.equals(source.unit())) {
                        return false;
                    }
                    copies.add(source.path());
                    return true;
                }
                if (build < 0 && BUILD_DIRECTORIES.contains(part)) {
                    build = i;
                }
                if (build >= 0 && part.equals("spotless-clean")) {
                    formatter = true;
                }
            }
            return false;
        });
        return List.copyOf(copies);
    }

    public static boolean sameDeclarations(CompilationUnit first, CompilationUnit second) {
        if (first.getTypes().isEmpty()
                || first.getTypes().size() != second.getTypes().size()
                || !first.getPackageDeclaration()
                        .map(p -> p.getNameAsString())
                        .equals(second.getPackageDeclaration().map(p -> p.getNameAsString()))) {
            return false;
        }
        for (int i = 0; i < first.getTypes().size(); i++) {
            if (first.getType(i).getClass() != second.getType(i).getClass()
                    || !first.getType(i)
                            .getNameAsString()
                            .equals(second.getType(i).getNameAsString())) {
                return false;
            }
        }
        return true;
    }

    public Optional<CompilationUnit> parse(Path file, JavaParser parser, TypeSolver solver, boolean reusable) {
        try {
            Optional<CompilationUnit> result =
                    reusable ? cache.parse(file, parser) : IncrementalJava.result(parser.parse(file));
            if (result.isEmpty()) {
                return Optional.empty();
            }
            CompilationUnit unit = result.get();
            unit.setData(Node.SYMBOL_RESOLVER_KEY, new JavaSymbolSolver(solver));
            unit.setData(TYPE_SOLVER, solver);
            // Настраиваем печать до того, как дерево будут читать несколько потоков.
            AstPrinting.prepare(unit);
            dropTokens(unit);
            return result;
        } catch (IOException | RuntimeException | StackOverflowError exception) {
            return Optional.empty();
        }
    }

    /**
     * Разборщик оставляет в каждом узле ссылку на список лексем файла. Правилам лексемы не нужны, а памяти они
     * занимают вдвое больше самого дерева: на проекте в несколько тысяч файлов из-за них кончалась куча.
     * Отключить их в настройках разборщика нельзя - без лексем он не собирает комментарии, - поэтому ссылки
     * убираются после разбора. Строки и колонки узлов при этом сохраняются
     */
    public static void dropTokens(CompilationUnit unit) {
        // Свободные комментарии входят в childNodes. Комментарий, привязанный к узлу,
        // хранится отдельно. Обход не меняет структуру дерева и не требует списка всех узлов.
        unit.walk(node -> {
            clearTokenRange(node);
            node.getComment().ifPresent(FileSystemSourceLoader::clearTokenRange);
        });
    }

    public static void clearTokenRange(Node node) {
        Range range = node.getRange().orElse(null);
        node.setTokenRange(null);
        node.setRange(range);
    }

    public ParserConfiguration configuration() {
        return new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setCharacterEncoding(StandardCharsets.UTF_8);
    }

    public List<Path> findJavaFiles(Path root, Predicate<Path> included) {
        // У обхода уже есть атрибуты файла. Отдельная проверка нужна только для ссылки.
        try (Stream<Path> paths = Files.find(
                root,
                Integer.MAX_VALUE,
                (path, attributes) ->
                        (attributes.isRegularFile() || attributes.isSymbolicLink() && Files.isRegularFile(path))
                                && path.getFileName().toString().endsWith(JAVA_EXTENSION))) {
            return paths.filter(included).sorted().toList();
        } catch (IOException exception) {
            throw new UncheckedIOException("Не удалось прочитать: " + root, exception);
        }
    }
}
