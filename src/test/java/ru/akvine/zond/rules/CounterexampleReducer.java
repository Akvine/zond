package ru.akvine.zond.rules;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/** Сокращает контрпример, каждый раз заново проверяя исходное расхождение. */
public final class CounterexampleReducer {
    public record Span(int start, int end) {
        public int size() {
            return end - start;
        }
    }

    public record Result(String source, int attempts, boolean exhausted) {}

    private final JavaParser parser = new JavaParser(new ParserConfiguration()
            .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21));

    public Result reduce(String source, Predicate<String> reproduces, int limit) {
        String best = source.replace("\r\n", "\n");
        if (limit < 1 || !reproduces.test(best)) {
            throw new IllegalArgumentException("Для сокращения нужен воспроизводимый пример и положительный лимит");
        }
        int attempts = 0;
        while (attempts < limit) {
            boolean changed = false;
            for (Span span : candidates(best)) {
                if (attempts == limit) {
                    return new Result(best, attempts, true);
                }
                attempts++;
                String candidate = best.substring(0, span.start()) + best.substring(span.end());
                if (parser.parse(candidate).isSuccessful() && reproduces.test(candidate)) {
                    best = candidate;
                    changed = true;
                    break;
                }
            }
            if (!changed) {
                return new Result(best, attempts, false);
            }
        }
        return new Result(best, attempts, true);
    }

    public List<Span> candidates(String source) {
        CompilationUnit unit = parser.parse(source).getResult().orElseThrow();
        List<Integer> lines = new ArrayList<>();
        lines.add(0);
        for (int i = 0; i < source.length(); i++) {
            if (source.charAt(i) == '\n') {
                lines.add(i + 1);
            }
        }
        List<Span> spans = new ArrayList<>();
        for (Node node : unit.findAll(Node.class)) {
            if (node instanceof BodyDeclaration<?> || node instanceof Statement
                    && node.getParentNode().orElse(null) instanceof BlockStmt) {
                Range range = node.getRange().orElseThrow();
                spans.add(new Span(lines.get(range.begin.line - 1) + range.begin.column - 1,
                        lines.get(range.end.line - 1) + range.end.column));
            }
        }
        spans.sort(Comparator.comparingInt(Span::size).reversed());
        return spans;
    }

    public static Path save(String name, Result reduced) {
        if (!name.matches("[a-zA-Z0-9_-]+")) {
            throw new IllegalArgumentException("Имя примера должно быть одним идентификатором");
        }
        try {
            Path folder = Files.createDirectories(Path.of("build", "reports", "accuracy"));
            return Files.writeString(folder.resolve(name + ".java"), reduced.source());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
