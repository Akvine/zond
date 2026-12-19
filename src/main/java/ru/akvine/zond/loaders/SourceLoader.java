package ru.akvine.zond.loaders;

import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.ModuleClasspath;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

public interface SourceLoader {
    int SINGLE_THREAD = 1;

    /**
     * @param root .java файл или директория, которая обходится рекурсивно
     */
    public default LoadResult load(Path root) {
        return load(root, path -> true);
    }

    /**
     * @param root     .java файл или директория, которая обходится рекурсивно
     * @param included какие из найденных файлов разбирать; остальные пропускаются до разбора
     */
    public default LoadResult load(Path root, Predicate<Path> included) {
        return load(root, included, List.of());
    }

    /**
     * @param classpath jar-файлы и папки с jar-файлами: библиотеки проекта, по которым разрешаются типы
     */
    public default LoadResult load(Path root, Predicate<Path> included, List<Path> classpath) {
        return load(root, included, classpath, SINGLE_THREAD);
    }

    /**
     * @param root      .java файл или директория, которая обходится рекурсивно
     * @param included  какие из найденных файлов разбирать; остальные пропускаются до разбора
     * @param classpath jar-файлы и папки с jar-файлами: библиотеки проекта, по которым разрешаются типы
     * @param threads   во сколько потоков разбирать файлы; 1 - по очереди
     */
    public LoadResult load(Path root, Predicate<Path> included, List<Path> classpath, int threads);

    public default LoadResult load(Path root, Predicate<Path> included, List<Path> classpath, int threads,
                                   ModuleClasspath modules) {
        return load(root, included, classpath, threads);
    }
}
