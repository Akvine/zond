package ru.akvine.zond.loaders;

import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.models.TextFile;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

public interface TextFileLoader {

    /**
     * @param root     файл или директория, которая обходится рекурсивно
     * @param included какие из найденных файлов читать
     * @return SQL-миграции, файлы сборки, Dockerfile и файлы сообщений
     */
    public List<TextFile> load(Path root, Predicate<Path> included);

    /** Загрузчик с доступом к файловой системе может отказаться от чтения до открытия файла. */
    public default List<TextFile> load(Path root, Predicate<Path> included, Predicate<FileKind> allowed) {
        return load(root, included).stream().filter(file -> allowed.test(file.type().getKind())).toList();
    }
}
