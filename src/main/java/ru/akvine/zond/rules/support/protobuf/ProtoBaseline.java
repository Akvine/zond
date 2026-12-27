package ru.akvine.zond.rules.support.protobuf;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.loaders.GitComparison;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.rules.support.ContractHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

public record ProtoBaseline(ContractHistory<ProtoDocument> history) {
    private static final ProtoBaseline NONE = new ProtoBaseline(new ContractHistory<>(Map::of));

    public static void attach(ScanContext context, Path repository, GitComparison range, ScanOptions options) {
        ContractHistory.changed(context, repository, range, options, TextFileType.PROTOBUF,
                        file -> Optional.of(ProtoParser.parse(file)))
                .ifPresent(history -> context.indexes().project(ProtoBaseline.class, () -> new ProtoBaseline(history)));
    }

    public static void attach(ScanContext context, Supplier<Map<Path, ProtoDocument>> reader) {
        context.indexes().project(ProtoBaseline.class, () -> new ProtoBaseline(new ContractHistory<>(reader)));
    }

    public static ProtoBaseline of(ScanContext context) {
        return context.indexes().project(ProtoBaseline.class, () -> NONE);
    }

    public Optional<ProtoDocument> before(Path file) {
        return history.before(file).filter(ProtoDocument::complete);
    }
}
