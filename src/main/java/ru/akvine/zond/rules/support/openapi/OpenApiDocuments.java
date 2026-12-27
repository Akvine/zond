package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;

import java.util.List;
import java.util.Optional;

/** Текст каждого контракта разбирается один раз во время сканирования модуля. */
public record OpenApiDocuments(List<ApiDocument> files) {
    public static List<ApiDocument> files(ScanContext context) {
        return context.indexes().module(OpenApiDocuments.class, () -> new OpenApiDocuments(
                context.textFiles().stream().filter(file -> file.type() == TextFileType.OPENAPI)
                        .map(ApiDocument::parse).flatMap(Optional::stream).toList())).files();
    }
}
