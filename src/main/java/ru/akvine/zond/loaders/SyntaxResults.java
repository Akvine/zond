package ru.akvine.zond.loaders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.SyntaxRule;

/**
 * Результаты для одной версии файла. Для каждого правила достаточно последнего
 * набора настроек, иначе повторные запуски с новыми настройками удерживают все старые.
 */
public final class SyntaxResults {
    public record Checked(SyntaxRule.Key key, List<Violation> issues) {}

    private final String contentHash;
    private final ConcurrentMap<Class<?>, Checked> latest = new ConcurrentHashMap<>();

    public SyntaxResults(byte[] content) {
        // Формат ключа должен совпадать с уже записанными сводками syntax-v1.
        this.contentHash = MethodStore.hash(new String(content, StandardCharsets.ISO_8859_1));
    }

    public List<Violation> check(SyntaxRule rule, SourceFile source) {
        SyntaxRule.Key key = rule.key();
        MethodStore store = AnalysisRun.of(source.unit())
                .map(run -> run.store)
                .filter(MethodStore::enabled)
                .orElse(null);
        if (store == null) {
            return checkInMemory(rule, source, key);
        }

        String identity = MethodStore.hash("syntax-v1\n" + contentHash + "\n" + source.path() + "\n"
                + key.rule().getName() + "\n" + rule.description() + "\n"
                + key.settings().analysisKey());
        if (store.previouslyClean(identity)) {
            return List.of();
        }
        List<Violation> issues = checkInMemory(rule, source, key);
        if (issues.isEmpty()) {
            store.rememberClean(identity);
        }
        return issues;
    }

    public List<Violation> checkInMemory(SyntaxRule rule, SourceFile source, SyntaxRule.Key key) {
        Checked cached = latest.get(key.rule());
        if (cached != null && cached.key().equals(key)) {
            return cached.issues();
        }
        return latest.compute(key.rule(), (type, previous) -> {
                    if (previous != null && previous.key().equals(key)) {
                        return previous;
                    }
                    return new Checked(key, List.copyOf(rule.check(source)));
                })
                .issues();
    }
}
