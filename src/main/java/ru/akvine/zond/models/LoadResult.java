package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.List;

/**
 * @param sources     успешно разобранные файлы для анализа
 * @param failedFiles файлы, которые не удалось разобрать
 * @param copies      прочитанные копии исходников в каталогах сборки
 */
public record LoadResult(List<SourceFile> sources, List<Path> failedFiles, List<Path> copies) {
    public LoadResult(List<SourceFile> sources, List<Path> failedFiles) {
        this(sources,failedFiles,List.of());
    }
}
