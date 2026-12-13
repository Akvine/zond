package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.SyntaxRule;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Кешируем только чистый синтаксис до подключения решателя, объявлений проекта и индексов правил. */
public final class IncrementalJava {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_FILES = 2048;
    private static final DataKey<Map<SyntaxRule.Key, List<Violation>>> RESULTS = new DataKey<>() {};
    private static final DataKey<String> CONTENT = new DataKey<>() {};
    private final LinkedHashMap<Path, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);
    private final LongAdder hits = new LongAdder();
    private int bytes;

    private record Entry(byte[] content, SoftReference<CompilationUnit> syntax,
                         Map<SyntaxRule.Key, List<Violation>> results) {}

    long hits() { return hits.sum(); }

    // Стабильная часть отсортированного списка. Иначе при обходе проекта больше лимита
    // первые файлы вытесняют последние до того, как загрузчик успеет ими воспользоваться.
    Set<Path> plan(List<Path> files) {
        Set<Path> selected = new HashSet<>();
        long remaining = MAX_BYTES;
        for (Path path : files) {
            if (selected.size() == MAX_FILES || remaining == 0) break;
            try {
                long size = Files.size(path);
                if (size > MAX_BYTES / 8 || size > remaining) continue;
                selected.add(path);
                remaining -= size;
            } catch (IOException ignored) {
                // При обычном разборе файл либо удастся прочитать, либо он попадёт в failedFiles.
            }
        }
        return selected;
    }

    public static List<Violation> check(SyntaxRule rule, SourceFile source) {
        var unit = source.unit();
        if (!unit.containsData(RESULTS)) return rule.check(source);
        var store = AnalysisRun.of(unit).map(run -> run.store).filter(MethodStore::enabled).orElse(null);
        var key = rule.key();
        var results = unit.getData(RESULTS);
        if (store == null || !unit.containsData(CONTENT))
            return results.computeIfAbsent(key,k -> List.copyOf(rule.check(source)));
        String identity = MethodStore.hash("syntax-v1\n" + unit.getData(CONTENT) + "\n" + source.path()
                + "\n" + key.rule().getName() + "\n" + rule.description() + "\n" + key.settings().analysisKey());
        if (store.previouslyClean(identity)) return List.of();
        var issues = results.computeIfAbsent(key,k -> List.copyOf(rule.check(source)));
        if (issues.isEmpty()) store.rememberClean(identity);
        return issues;
    }

    private synchronized Entry lookup(Path path) {
        return entries.get(path);
    }

    private synchronized void put(Path path, Entry entry) {
        Entry old = entries.put(path, entry);
        if (old != null) bytes -= old.content.length;
        bytes += entry.content.length;
        while (entries.size() > MAX_FILES || bytes > MAX_BYTES) {
            bytes -= entries.pollFirstEntry().getValue().content.length;
        }
    }

    Optional<CompilationUnit> parse(Path path, ParserConfiguration config) throws IOException {
        byte[] content = Files.readAllBytes(path);
        Entry entry = lookup(path);
        CompilationUnit clean = entry != null && Arrays.equals(entry.content, content) ? entry.syntax.get() : null;
        if (clean == null) {
            var parsed = result(new JavaParser(config).parse(new ByteArrayInputStream(content), StandardCharsets.UTF_8));
            if (parsed.isEmpty()) return Optional.empty();
            clean = parsed.get();
            entry = new Entry(content, new SoftReference<>(clean), new ConcurrentHashMap<>());
            put(path, entry);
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
            return result(new JavaParser(config).parse(path));
        }
        unit.setStorage(path, StandardCharsets.UTF_8);
        unit.setData(RESULTS, entry.results);
        unit.setData(CONTENT, MethodStore.hash(new String(content,StandardCharsets.ISO_8859_1)));
        return Optional.of(unit);
    }

    static Optional<CompilationUnit> result(ParseResult<CompilationUnit> result) {
        return result.isSuccessful() ? result.getResult() : Optional.empty();
    }
}
