package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.GitComparison;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.rules.support.ContractHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

public record OpenApiBaseline(ContractHistory<ApiDocument> history) {
    private static final OpenApiBaseline NONE = new OpenApiBaseline(new ContractHistory<>(Map::of));

    public static void attach(ScanContext context, Path repository, GitComparison range, ScanOptions options) {
        ContractHistory.changed(context, repository, range, options, TextFileType.OPENAPI,
                        ApiDocument::parse)
                .ifPresent(history -> context.indexes().project(OpenApiBaseline.class, () -> new OpenApiBaseline(history)));
    }

    public static void attach(ScanContext context, Supplier<Map<Path, ApiDocument>> reader) {
        context.indexes().project(OpenApiBaseline.class, () -> new OpenApiBaseline(new ContractHistory<>(reader)));
    }

    public static OpenApiBaseline of(ScanContext context) {
        return context.indexes().project(OpenApiBaseline.class, () -> NONE);
    }

    public Optional<ApiDocument> before(Path file) {
        return history.before(file).filter(document -> document.duplicates().isEmpty());
    }
}
