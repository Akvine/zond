package ru.akvine.zond.models;

import lombok.EqualsAndHashCode;
import lombok.ToString;
import lombok.Value;
import lombok.experimental.Accessors;

import java.nio.file.Path;
import java.util.List;

/** Файлы, которые видят правила одного проекта или независимого модуля. */
@Value
@Accessors(fluent = true)
public class ScanContext {
    private final Path root;
    private final List<SourceFile> sources;
    private final List<ConfigFile> configFiles;
    private final List<TextFile> textFiles;

    // Файлы всей папки нужны, чтобы найти соседние модули и родительский pom.xml.
    private final List<TextFile> folderFiles;

    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final ContextIndexes indexes;

    public ScanContext(Path root, List<SourceFile> sources, List<ConfigFile> configFiles, List<TextFile> textFiles) {
        this(root, sources, configFiles, textFiles, textFiles);
    }

    public ScanContext(Path root, List<SourceFile> sources, List<ConfigFile> configFiles,
                       List<TextFile> textFiles, List<TextFile> folderFiles) {
        this(root, sources, configFiles, textFiles, folderFiles, new ContextIndexes());
    }

    private ScanContext(Path root, List<SourceFile> sources, List<ConfigFile> configFiles,
                        List<TextFile> textFiles, List<TextFile> folderFiles, ContextIndexes indexes) {
        this.root = root;
        this.sources = List.copyOf(sources);
        this.configFiles = List.copyOf(configFiles);
        this.textFiles = List.copyOf(textFiles);
        this.folderFiles = textFiles == folderFiles ? this.textFiles : List.copyOf(folderFiles);
        this.indexes = indexes;
    }

    public ScanContext forModule(List<SourceFile> code, List<ConfigFile> configs, List<TextFile> files) {
        return new ScanContext(root, code, configs, files, folderFiles, indexes.forModule());
    }

    /** Только локальные правила могут пропустить неизменённые исходники и конфигурации. */
    public ScanContext forLocalRules(ScanOptions options) {
        if (!options.changedOnly()) {
            return this;
        }
        return forModule(
                sources.stream().filter(file -> options.isChanged(file.path())).toList(),
                configFiles.stream().filter(file -> options.isChanged(file.path())).toList(),
                textFiles);
    }
}
