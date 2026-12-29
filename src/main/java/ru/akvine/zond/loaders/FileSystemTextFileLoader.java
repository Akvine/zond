package ru.akvine.zond.loaders;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.JsonHeader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

@Component
public class FileSystemTextFileLoader implements TextFileLoader {
    private static final int MAX_FILE_MEGABYTES = 32;
    private static final long MAX_FILE_BYTES = MAX_FILE_MEGABYTES * 1024L * 1024L;

    // Каталоги сборки и служебные: там лежат копии тех же файлов либо чужой код
    private static final Set<String> SKIPPED_DIRECTORIES =
            Set.of("build", "target", "out", "node_modules", ".git", ".gradle", ".idea");

    @Override
    public List<TextFile> load(Path root, Predicate<Path> included) {
        return load(root, included, kind -> kind != FileKind.SENSITIVE_FILES);
    }

    @Override
    public List<TextFile> load(Path root, Predicate<Path> included, Predicate<FileKind> allowed) {
        List<TextFile> files = new ArrayList<>();
        List<Path> paths = ResourceFiles.list(root, SKIPPED_DIRECTORIES,
                file -> candidate(file, allowed) && included.test(file));
        for (Path path : paths) {
            read(path, allowed).ifPresent(files::add);
        }
        return files;
    }

    public boolean candidate(Path file, Predicate<FileKind> allowed) {
        if (TextFileType.isCandidate(file, allowed)) {
            return true;
        }
        if (!allowed.test(FileKind.SENSITIVE_FILES) || !SensitiveResources.supports(file)) {
            return false;
        }
        // У JSON, XML и YAML тип уточняется по содержимому. Нельзя переопределять уже известный тип.
        return !TextFileType.isCandidate(file) || TextFileType.requiresContent(file);
    }

    // Файл в другой кодировке или недоступный для чтения пропускаем
    public Optional<TextFile> read(Path path) {
        return read(path, kind -> kind != FileKind.SENSITIVE_FILES);
    }

    public Optional<TextFile> read(Path path, Predicate<FileKind> allowed) {
        try {
            // Файл читается в память целиком. Миграции, манифесты и файлы сборки занимают килобайты, а дамп базы
            // или выгрузка данных на сотни мегабайт исчерпали бы память самой проверки
            if (Files.size(path) > MAX_FILE_BYTES) {
                System.err.println("Файл " + path + " пропущен: он больше " + MAX_FILE_MEGABYTES + " МБ");
                return Optional.empty();
            }
            boolean extra = allowed.test(FileKind.SENSITIVE_FILES) && SensitiveResources.supports(path)
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
            if (!TextFileType.isCandidate(path)) {
                return additional(path, extra);
            }
            if (JsonHeader.matches(path)) {
                Optional<TextFileType> type = JsonHeader.of(path);
                if (type.isEmpty()) {
                    return additional(path, extra);
                }
                return allowed.test(type.get().getKind())
                        ? Optional.of(new TextFile(path, Files.readAllLines(path, StandardCharsets.UTF_8), type.get()))
                        : Optional.empty();
            }
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            // XML и YAML бывают какими угодно: что это за файл, видно только по содержимому
            Optional<TextFileType> type = TextFileType.of(path, lines);
            if (type.isEmpty()) {
                return additional(path, extra);
            }
            return type.filter(item -> allowed.test(item.getKind())).map(item -> new TextFile(path, lines, item));
        } catch (IOException | RuntimeException exception) {
            System.err.println("Не удалось прочитать " + path + ": " + exception.getMessage());
            return Optional.empty();
        }
    }

    // Сырые выгрузки и дополнительные настройки читаются по одному при построении индекса.
    // У остальных правил нет причин хранить их содержимое до конца анализа.
    public Optional<TextFile> additional(Path path, boolean accepted) {
        return accepted ? Optional.of(new TextFile(path, List.of(), TextFileType.SENSITIVE_RESOURCE)) : Optional.empty();
    }
}
