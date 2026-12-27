package ru.akvine.zond.loaders;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.JsonHeader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
        List<TextFile> files = new ArrayList<>();
        List<Path> paths = ResourceFiles.list(root, SKIPPED_DIRECTORIES,
                file -> TextFileType.isCandidate(file) && included.test(file));
        for (Path path : paths) {
            read(path).ifPresent(files::add);
        }
        return files;
    }

    // Файл в другой кодировке или недоступный для чтения пропускаем
    public Optional<TextFile> read(Path path) {
        try {
            // Файл читается в память целиком. Миграции, манифесты и файлы сборки занимают килобайты, а дамп базы
            // или выгрузка данных на сотни мегабайт исчерпали бы память самой проверки
            if (Files.size(path) > MAX_FILE_BYTES) {
                System.err.println("Файл " + path + " пропущен: он больше " + MAX_FILE_MEGABYTES + " МБ");
                return Optional.empty();
            }
            if (JsonHeader.matches(path)) {
                Optional<TextFileType> type = JsonHeader.of(path);
                if (type.isEmpty()) {
                    return Optional.empty();
                }
                return Optional.of(new TextFile(path, Files.readAllLines(path, StandardCharsets.UTF_8), type.get()));
            }
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            // XML и YAML бывают какими угодно: что это за файл, видно только по содержимому
            return TextFileType.of(path, lines).map(type -> new TextFile(path, lines, type));
        } catch (IOException | RuntimeException exception) {
            System.err.println("Не удалось прочитать " + path + ": " + exception.getMessage());
            return Optional.empty();
        }
    }
}
