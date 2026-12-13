package ru.akvine.zond.loaders;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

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
        if (!Files.exists(root)) {
            return files;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).filter(p -> isChecked(root,p)).filter(included).sorted().toList()) {
                read(path, files);
            }
        } catch (IOException | RuntimeException exception) {
            // Каталог, который не удалось обойти, не должен ронять проверку кода
            return files;
        }
        return files;
    }

    // Файл в другой кодировке или недоступный для чтения пропускаем
    private void read(Path path, List<TextFile> files) {
        try {
            // Файл читается в память целиком. Миграции, манифесты и файлы сборки занимают килобайты, а дамп базы
            // или выгрузка данных на сотни мегабайт исчерпали бы память самой проверки
            if (Files.size(path) > MAX_FILE_BYTES) {
                System.err.println("Файл " + path + " пропущен: он больше " + MAX_FILE_MEGABYTES + " МБ");
                return;
            }
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            // XML и YAML бывают какими угодно: что это за файл, видно только по содержимому
            TextFileType.of(path, lines).ifPresent(type -> files.add(new TextFile(path, lines, type)));
        } catch (IOException | RuntimeException exception) {
            System.err.println("Не удалось прочитать " + path + ": " + exception.getMessage());
        }
    }

    private boolean isChecked(Path root, Path path) {
        for (Path part : root.relativize(path)) {
            if (SKIPPED_DIRECTORIES.contains(part.toString())) {
                return false;
            }
        }
        return TextFileType.isCandidate(path);
    }
}
