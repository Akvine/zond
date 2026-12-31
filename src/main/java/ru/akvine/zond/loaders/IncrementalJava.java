package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.SyntaxRule;

/** Кешируем только чистый синтаксис до подключения решателя, объявлений проекта и индексов правил. */
public final class IncrementalJava {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_FILES = 2048;
    private static final DataKey<SyntaxResults> RESULTS = new DataKey<>() {};

    private final LinkedHashMap<Path, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);
    private final LongAdder hits = new LongAdder();
    private int bytes;

    public record Entry(byte[] content, SoftReference<CompilationUnit> syntax, SyntaxResults results) {}

    public long hits() {
        return hits.sum();
    }

    // Стабильная часть отсортированного списка. Иначе при обходе проекта больше лимита
    // первые файлы вытесняют последние до того, как загрузчик успеет ими воспользоваться.
    public Set<Path> plan(List<Path> files) {
        Set<Path> selected = new HashSet<>();
        long remaining = MAX_BYTES;
        for (Path path : files) {
            if (selected.size() == MAX_FILES || remaining == 0) {
                break;
            }
            try {
                long size = Files.size(path);
                if (size > MAX_BYTES / 8 || size > remaining) {
                    continue;
                }
                selected.add(path);
                remaining -= size;
            } catch (IOException ignored) {
                // При обычном разборе файл либо удастся прочитать, либо он попадёт в failedFiles.
            }
        }
        return selected;
    }

    public static List<Violation> check(SyntaxRule rule, SourceFile source) {
        CompilationUnit unit = source.unit();
        if (!unit.containsData(RESULTS)) {
            return rule.check(source);
        }
        return unit.getData(RESULTS).check(rule, source);
    }

    public Optional<CompilationUnit> parse(Path path, JavaParser parser) throws IOException {
        return result(parseResult(path, parser));
    }

    /** Сохраняет диагностику парсера при отказе. В кеш попадают только деревья без ошибок. */
    public ParseResult<CompilationUnit> parseResult(Path path, JavaParser parser) throws IOException {
        byte[] content = Files.readAllBytes(path);
        Entry entry;
        // LinkedHashMap в режиме accessOrder меняет порядок записей даже при чтении.
        synchronized (entries) {
            entry = entries.get(path);
        }
        boolean unchanged = entry != null && Arrays.equals(entry.content(), content);
        CompilationUnit clean = unchanged ? entry.syntax().get() : null;
        if (clean == null) {
            ParseResult<CompilationUnit> parsed = UnnamedBindings.accept(
                    parser.parse(new ByteArrayInputStream(content), StandardCharsets.UTF_8));
            if (!parsed.isSuccessful()) {
                return parsed;
            }
            clean = parsed.getResult().orElseThrow();
            // При очистке мягкой ссылки сборщиком мусора результаты правил остаются актуальными.
            SyntaxResults results = unchanged ? entry.results() : new SyntaxResults(content);
            entry = new Entry(content, new SoftReference<>(clean), results);
            synchronized (entries) {
                Entry old = entries.put(path, entry);
                if (old != null) {
                    bytes -= old.content().length;
                }
                bytes += content.length;
                while (entries.size() > MAX_FILES || bytes > MAX_BYTES) {
                    bytes -= entries.pollFirstEntry().getValue().content().length;
                }
            }
        } else {
            hits.increment();
        }

        // Копируем до удаления токенов, иначе JavaParser теряет позиции при клонировании.
        CompilationUnit unit;
        try {
            synchronized (clean) {
                unit = clean.clone();
            }
        } catch (RuntimeException | StackOverflowError failedCopy) {
            // Оптимизация не должна скрывать файл, который разбирается обычным путём.
            return UnnamedBindings.accept(parser.parse(path));
        }
        unit.setStorage(path, StandardCharsets.UTF_8);
        unit.setData(RESULTS, entry.results());
        return new ParseResult<>(unit, List.of(), null);
    }

    public static Optional<CompilationUnit> result(ParseResult<CompilationUnit> result) {
        return result.isSuccessful() ? result.getResult() : Optional.empty();
    }
}
