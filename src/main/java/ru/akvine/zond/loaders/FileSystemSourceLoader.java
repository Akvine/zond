package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.stream.Stream;

@Component
public class FileSystemSourceLoader implements SourceLoader {
    /**
     * Решатель типов, с которым разобран файл: по нему правила находят класс по его имени
     */
    public static final DataKey<TypeSolver> TYPE_SOLVER = new DataKey<>() {
    };

    private static final String JAVA_EXTENSION = ".java";
    private final IncrementalJava cache = new IncrementalJava();
    @Value("${zond.scan.incremental:true}")
    private boolean incremental = true;

    long cacheHits() { return cache.hits(); }

    @Override
    public LoadResult load(Path root, Predicate<Path> included, List<Path> classpath, int threads) {
        if (!Files.exists(root)) {
            throw new IllegalArgumentException("Путь не существует: " + root);
        }

        // Разрешение типов ленивое: деревья получают ссылку на решатель, а считается тип только когда его спросит правило
        ProjectTypeSolver typeSolver = new ProjectTypeSolver(classpath);
        ParserConfiguration configuration = configuration();

        List<Path> files = findJavaFiles(root, included);
        Set<Path> reusable = incremental ? cache.plan(files) : Set.of();
        List<Optional<CompilationUnit>> units = threads <= 1
                ? files.stream().map(file -> parse(file, configuration, typeSolver.solver(), reusable.contains(file))).toList()
                : parseInParallel(files, configuration, typeSolver.solver(), threads, reusable);

        List<SourceFile> sources = new ArrayList<>();
        List<Path> failedFiles = new ArrayList<>();
        for (int index = 0; index < files.size(); index++) {
            Path file = files.get(index);
            units.get(index).ifPresentOrElse(
                    unit -> sources.add(new SourceFile(file, unit)),
                    () -> failedFiles.add(file));
        }

        List<CompilationUnit> parsed = sources.stream().map(SourceFile::unit).toList();
        ProjectSubtypes subtypes = ProjectSubtypes.of(parsed);
        ProjectDeclarations declarations = ProjectDeclarations.of(parsed);
        var bytecode = typeSolver.jars().isEmpty() ? null : new BytecodeContracts(typeSolver.jars());
        sources.forEach(source -> {
            if (bytecode != null) source.unit().setData(BytecodeContracts.KEY, bytecode);
            source.unit().setData(ProjectSubtypes.KEY, subtypes);
            source.unit().setData(ProjectDeclarations.KEY, declarations);
        });

        // Файлы, которые решатель разбирает сам, тоже должны уметь разрешать свои типы
        typeSolver.addSources(sources, configuration()
                .setSymbolResolver(new JavaSymbolSolver(typeSolver.solver())));
        return new LoadResult(sources, failedFiles);
    }

    // Файлы независимы друг от друга, а порядок результата задается списком файлов, а не тем, кто раньше закончил
    private List<Optional<CompilationUnit>> parseInParallel(
            List<Path> files, ParserConfiguration configuration, TypeSolver solver, int threads, Set<Path> reusable) {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Optional<CompilationUnit>>> futures = new ArrayList<>();
            for (Path file : files) {
                futures.add(executor.submit(() -> parse(file, configuration, solver, reusable.contains(file))));
            }
            List<Optional<CompilationUnit>> units = new ArrayList<>();
            for (Future<Optional<CompilationUnit>> future : futures) {
                units.add(await(future));
            }
            return units;
        } finally {
            executor.shutdownNow();
        }
    }

    private Optional<CompilationUnit> await(Future<Optional<CompilationUnit>> future) {
        try {
            return future.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Загрузка кода прервана", exception);
        } catch (ExecutionException exception) {
            return Optional.empty();
        }
    }

    // Разборщик хранит состояние и не рассчитан на несколько потоков - на каждый файл создается свой
    private Optional<CompilationUnit> parse(Path file, ParserConfiguration configuration, TypeSolver solver,
                                            boolean reusable) {
        try {
            var result = reusable ? cache.parse(file, configuration)
                    : IncrementalJava.result(new JavaParser(configuration).parse(file));
            if (result.isEmpty()) return Optional.empty();
            CompilationUnit unit = result.get();
            unit.setData(Node.SYMBOL_RESOLVER_KEY, new JavaSymbolSolver(solver));
            unit.setData(TYPE_SOLVER, solver);
            // Правила в разных потоках печатают узлы одного файла. Печать настраивается сейчас, пока с файлом
            // работает один поток, чтобы правила потом только читали дерево
            AstPrinting.prepare(unit);
            dropTokens(unit);
            return Optional.of(unit);
        } catch (IOException | RuntimeException exception) {
            return Optional.empty();
        }
    }

    /**
     * Разборщик оставляет в каждом узле ссылку на список лексем файла. Правилам лексемы не нужны, а памяти они
     * занимают вдвое больше самого дерева: на проекте в несколько тысяч файлов из-за них кончалась куча.
     * Отключить их в настройках разборщика нельзя - без лексем он не собирает комментарии, - поэтому ссылки
     * убираются после разбора. Строки и колонки узлов при этом сохраняются
     */
    static void dropTokens(CompilationUnit unit) {
        List<Node> nodes = new ArrayList<>();
        // Комментарий узла в обход дерева не попадает, а держит тот же список лексем
        unit.walk(node -> {
            nodes.add(node);
            node.getComment().ifPresent(nodes::add);
        });
        nodes.addAll(unit.getAllContainedComments());
        for (Node node : nodes) {
            Range range = node.getRange().orElse(null);
            node.setTokenRange(null);
            node.setRange(range);
        }
    }

    private ParserConfiguration configuration() {
        return new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setCharacterEncoding(StandardCharsets.UTF_8);
    }

    private List<Path> findJavaFiles(Path root, Predicate<Path> included) {
        try (Stream<Path> paths = Files.walk(root)) {
            return paths
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(JAVA_EXTENSION))
                    .filter(included)
                    .sorted()
                    .toList();
        } catch (IOException exception) {
            throw new UncheckedIOException("Не удалось прочитать: " + root, exception);
        }
    }
}
