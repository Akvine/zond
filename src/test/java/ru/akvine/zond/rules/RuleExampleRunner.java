package ru.akvine.zond.rules;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.rules.support.openapi.ApiDocument;
import ru.akvine.zond.rules.support.openapi.OpenApiBaseline;
import ru.akvine.zond.rules.support.protobuf.ProtoBaseline;
import ru.akvine.zond.rules.support.protobuf.ProtoDocument;
import ru.akvine.zond.rules.support.protobuf.ProtoParser;
import ru.akvine.zond.services.ConfigNames;

/** Запускает одно правило на изолированном наборе исходников и ресурсов с привязкой типов проекта. */
public final class RuleExampleRunner {
    private RuleExampleRunner() {
    }

    public static List<Violation> check(Rule rule, Map<String, String> files, Path root) throws IOException {
        List<Path> library = new ArrayList<>();
        List<Path> code = new ArrayList<>();
        for (Map.Entry<String, String> item : files.entrySet()) {
            Path path = root.resolve(item.getKey()).normalize();
            if (!path.startsWith(root)) {
                throw new IllegalArgumentException(item.getKey());
            }
            if (item.getKey().startsWith("library/") && item.getKey().endsWith(".java")) {
                Files.createDirectories(path.getParent());
                library.add(Files.writeString(path, item.getValue()));
            } else if (item.getKey().endsWith(".java")) {
                Files.createDirectories(path.getParent());
                code.add(Files.writeString(path, item.getValue()));
            } else {
                Files.createDirectories(path.getParent());
                Files.writeString(path, item.getValue());
            }
        }
        List<Path> classpath = library.isEmpty() ? List.of() : List.of(compileLibrary(root, library));
        List<SourceFile> sources = code.isEmpty() ? List.of()
                : new FileSystemSourceLoader().load(root, code::contains, classpath, 1).sources();
        if (sources.size() != code.size()) {
            throw new IllegalStateException("Не все файлы примера удалось разобрать в " + root);
        }
        if (rule instanceof ConfigRule config && !(rule instanceof ContextRule)) {
            return new FileSystemConfigLoader().load(root, file -> true, ConfigNames.of(sources)).stream()
                    .flatMap(file -> config.checkConfig(file).stream())
                    .toList();
        }
        if (rule instanceof ContextRule contextual) {
            Path baseline = root.resolve("ancestor");
            ScanContext context = files.size() == code.size()
                    ? new ScanContext(root, sources, List.of(), List.of())
                    : new ScanContext(root, sources,
                            new FileSystemConfigLoader().load(root, file -> true, ConfigNames.of(sources)),
                            new FileSystemTextFileLoader().load(root, file -> !file.startsWith(baseline)));
            if (Files.isDirectory(baseline)) {
                Map<Path, ProtoDocument> previous = new HashMap<>();
                Map<Path, ApiDocument> api = new HashMap<>();
                new FileSystemTextFileLoader().load(baseline, file -> true).forEach(file -> {
                    Path target = root.resolve(baseline.relativize(file.path()));
                    if (file.type() == TextFileType.PROTOBUF) {
                        previous.put(target, ProtoParser.parse(file));
                    } else if (file.type() == TextFileType.OPENAPI) {
                        ApiDocument.parse(file).ifPresent(document -> api.put(target, document));
                    }
                });
                ProtoBaseline.attach(context, () -> previous);
                OpenApiBaseline.attach(context, () -> api);
            }
            return contextual.checkContext(context);
        }
        if (rule instanceof ProjectRule project) {
            return project.checkProject(sources);
        }
        return sources.stream().flatMap(source -> rule.check(source).stream()).toList();
    }

    /** Отдельная компиляция зависимости позволяет проверить выбор перегрузки именно по байткоду. */
    private static Path compileLibrary(Path root, List<Path> dependency)
            throws IOException {
        Path classes = Files.createDirectories(root.resolve("classes"));
        List<String> options = new ArrayList<>(List.of("-proc:none", "-encoding", "UTF-8", "-d", classes.toString()));
        dependency.stream().map(Path::toString).forEach(options::add);
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new));
        if (status != 0) {
            throw new IllegalStateException("Не удалось собрать библиотеку для примера");
        }
        // Javassist на Windows может удерживать JAR открытым до завершения JVM.
        Path directory = Files.createDirectories(Path.of("build/tmp/contracts"));
        Path jar = Files.createTempFile(directory, "api-", ".jar").toAbsolutePath();
        jar.toFile().deleteOnExit();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar));
                Stream<Path> entries = Files.walk(classes)) {
            for (Path file : entries.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
        return jar;
    }
}
