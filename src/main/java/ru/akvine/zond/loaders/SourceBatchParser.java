package ru.akvine.zond.loaders;

import com.github.javaparser.ast.CompilationUnit;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import ru.akvine.zond.concurrent.ParallelWork;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;

/**
 * На каждый рабочий поток создаётся один разборщик. Поток забирает следующий
 * свободный индекс, поэтому крупный файл не задерживает обработку остальных.
 */
public final class SourceBatchParser {
    @FunctionalInterface
    public interface Parser {
        public Optional<CompilationUnit> parse(Path file);
    }

    private final Supplier<Parser> parserFactory;

    public SourceBatchParser(Supplier<Parser> parserFactory) {
        this.parserFactory = parserFactory;
    }

    public LoadResult parse(List<Path> files, int threads) {
        CompilationUnit[] units = new CompilationUnit[files.size()];
        ParallelWork.forEach(files.size(), threads, () -> {
            Parser parser = parserFactory.get();
            return index -> units[index] = parser.parse(files.get(index)).orElse(null);
        });

        // К моменту чтения массива все рабочие потоки завершены. Порядок задаётся
        // исходным списком файлов, каждый элемент массива записывался одним потоком.
        List<SourceFile> sources = new ArrayList<>(files.size());
        List<Path> failedFiles = new ArrayList<>();
        for (int index = 0; index < files.size(); index++) {
            Path file = files.get(index);
            if (units[index] == null) {
                failedFiles.add(file);
            } else {
                sources.add(new SourceFile(file, units[index]));
            }
        }
        return new LoadResult(sources, failedFiles);
    }
}
