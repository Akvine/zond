package ru.akvine.zond.rules;

import com.sun.source.util.JavacTask;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.services.Scanner;

/** Gradle reduceExample. Компилятор проверяет типы без запуска кода и процессоров аннотаций. */
public final class ReduceExample {
    private final Scanner scanner;
    private final Path scratch;
    private final String anchor;
    private final ScanOptions options;
    private final int expected;

    public ReduceExample(Scanner scanner, Path scratch, String anchor, String rule, int expected) {
        this.scanner = scanner;
        this.scratch = scratch;
        this.anchor = anchor;
        this.options = ScanOptions.defaults().withOnlyRules(rule);
        this.expected = expected;
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 3 || args.length > 4) {
            throw new IllegalArgumentException("Укажите файл .java, код правила, строку и при необходимости число находок");
        }
        Path input = Path.of(args[0]);
        String code = args[1];
        int line = Integer.parseInt(args[2]);
        int count = args.length == 4 ? Integer.parseInt(args[3]) : 1;
        String original = Files.readString(input);
        List<String> lines = original.lines().map(String::strip).toList();
        if (!input.toString().endsWith(".java") || line < 1 || line > lines.size() || count < 0
                || lines.get(line - 1).isBlank() || !code.matches("jr:[0-9]+")) {
            throw new IllegalArgumentException("Проверьте имя файла, правило, строку и ожидаемое число находок");
        }
        String anchor = lines.get(line - 1);
        if (lines.stream().filter(anchor::equals).count() != 1) {
            throw new IllegalArgumentException("Выберите неповторяющуюся строку примера");
        }
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(RuleSettings.class);
            context.scan("ru.akvine.zond.rules");
            context.refresh();
            Rule rule = context.getBeansOfType(Rule.class).values().stream()
                    .filter(candidate -> code.equals(candidate.code())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Неизвестное правило " + code));
            Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                    new FileSystemTextFileLoader(), List.of(rule), (number, total, current) -> {},
                    context.getBean(RuleSettings.class));
            Path folder = Files.createTempDirectory(Files.createDirectories(Path.of("build/tmp")), "reduce-");
            ReduceExample example = new ReduceExample(scanner, folder.resolve(input.getFileName()), anchor, code, count);
            try {
                CounterexampleReducer.Result reduced = new CounterexampleReducer().reduce(original, example::reproduces, 96);
                Path output = Files.createTempDirectory(Files.createDirectories(Path.of("build/reports/accuracy")),
                        code.replace(':', '-') + "-").resolve(input.getFileName());
                Files.writeString(output, reduced.source());
                System.out.println("Сохранён пример " + output + " · " + original.length() + " → "
                        + reduced.source().length() + " символов" + (reduced.exhausted() ? " · достигнут лимит" : ""));
            } finally {
                Files.deleteIfExists(example.scratch);
                Files.deleteIfExists(folder);
            }
        }
    }

    public boolean reproduces(String candidate) {
        List<String> lines = candidate.lines().map(String::strip).toList();
        int line = lines.indexOf(anchor) + 1;
        if (line == 0) {
            return false;
        }
        try {
            Files.writeString(scratch, candidate);
            if (!compiles(scratch)) {
                return false;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        ScanResult result = scanner.scan(scratch.getParent(), options);
        return result.rulesCount() == 1 && result.failedFiles().isEmpty() && !result.insights().partial()
                && result.violations().stream().filter(issue -> issue.line() == line).count() == expected;
    }

    public static boolean compiles(Path file) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjects(file));
            task.analyze();
            return diagnostics.getDiagnostics().stream().noneMatch(entry -> entry.getKind() == Diagnostic.Kind.ERROR);
        }
    }
}
