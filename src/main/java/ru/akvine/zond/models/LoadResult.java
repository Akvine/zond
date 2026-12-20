package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.List;

/**
 * @param sources     успешно разобранные файлы для анализа
 * @param failedFiles файлы, которые не удалось разобрать
 * @param copies      прочитанные копии исходников в каталогах сборки
 * @param failedLibraries отсутствующие или повреждённые записи classpath
 * @param diagnostics причины отказа или частичного восстановления синтаксиса
 */
public record LoadResult(List<SourceFile> sources, List<Path> failedFiles, List<Path> copies,
                         List<Path> failedLibraries, List<JavaParseDiagnostic> diagnostics) {
    public LoadResult {
        diagnostics = List.copyOf(diagnostics);
    }

    public LoadResult(List<SourceFile> sources, List<Path> failedFiles, List<Path> copies, List<Path> failedLibraries) {
        this(sources, failedFiles, copies, failedLibraries, List.of());
    }

    public LoadResult(List<SourceFile> sources, List<Path> failedFiles, List<Path> copies) {
        this(sources, failedFiles, copies, List.of());
    }

    public LoadResult(List<SourceFile> sources, List<Path> failedFiles) {
        this(sources, failedFiles, List.of());
    }
}
