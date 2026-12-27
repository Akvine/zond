package ru.akvine.zond.rules.support.protobuf;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;

import java.util.List;

/** Одна модель для правил схемы и проверок Java-обработчиков gRPC в рамках текущего модуля. */
public final class ProtoIndex {
    private final List<ProtoDocument> files;

    private ProtoIndex(ScanContext context) {
        files = context.textFiles().stream()
                .filter(file -> file.type() == TextFileType.PROTOBUF)
                .map(ProtoParser::parse)
                .filter(ProtoDocument::complete)
                .toList();
    }

    public static List<ProtoDocument> files(ScanContext context) {
        return context.indexes().module(ProtoIndex.class, () -> new ProtoIndex(context)).files;
    }
}
