package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.FlywayVersion;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cql.CqlTable.Name;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Единственный проход по CQL-файлам модуля и подготовленным строкам Java.
 * После сканирования остаются только координаты и сообщения проверок. */
public final class CqlChecks {
    public enum Kind {
        PRIMARY, DUPLICATE, KEY_COLUMN, KEY_TYPE, STATIC, MIXED_COUNTERS, TYPE_ARGUMENTS, FROZEN,
        ELEMENT_TYPE, CLUSTERING, TTL, COUNTER_OPTIONS, COLUMN, FILTER, PREDICATE, CONTAINS, LITERAL,
        SELECTION, PARTITION_ORDER, SORT, LIMIT, DISTINCT, GROUP, WRITE_KEY, WIDTH, DUPLICATE_WRITE,
        COLLECTION, NULL_MEMBER, WRITE_RESTRICTION, STATIC_WRITE, KEY_WRITE, ASSIGNMENT, CONDITIONAL_TIME,
        COUNTER_WRITE, FROZEN_WRITE
    }

    @FunctionalInterface
    public interface Sink {
        public void report(Kind kind, String detail);
    }

    public record Finding(Path file, int line, String detail) {
    }

    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private CqlChecks(ScanContext context) {
        CqlSchema schema = new CqlSchema();
        List<TextFile> files = context.textFiles().stream()
                .filter(file -> file.type() == TextFileType.CQL)
                .sorted(Comparator.comparing(TextFile::path))
                .toList();
        for (TextFile file : FlywayVersion.order(files)) {
            inspectScript(file, schema);
        }
        for (SourceFile source : context.sources()) {
            CqlJava.inspect(source, (node, query) -> {
                int line = node.getBegin().map(position -> position.line).orElse(1);
                for (CqlTokens statement : CqlLexer.read(query)) {
                    inspect(statement, "", schema, at(source.path(), line));
                }
            });
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        CqlChecks result = context.indexes().module(CqlChecks.class, () -> new CqlChecks(context));
        for (Finding finding : result.findings.getOrDefault(kind, List.of())) {
            scan.report(finding.file(), finding.line(), finding.detail());
        }
    }

    private void inspectScript(TextFile file, CqlSchema schema) {
        String keyspace = "";
        for (CqlTokens statement : CqlLexer.read(String.join("\n", file.lines()))) {
            if (statement.is(0, "use")) {
                keyspace = statement.name(1);
                continue;
            }
            Sink sink = at(file.path(), statement.line());
            schema.apply(statement, keyspace, sink);
            inspect(statement, keyspace, schema, sink);
        }
    }

    private static void inspect(CqlTokens tokens, String keyspace, CqlSchema schema, Sink sink) {
        int start = switch (tokens.symbol(0)) {
            case "select", "delete" -> tokens.find(1, "from") + 1;
            case "insert" -> tokens.is(1, "into") ? 2 : 0;
            case "update" -> 1;
            default -> 0;
        };
        if (start <= 0 || tokens.name(start).isEmpty()) {
            return;
        }
        Name name = Name.of(tokens, start, keyspace);
        CqlTable table = schema.resolve(name).orElse(null);
        int end = Name.end(tokens, start);
        if (tokens.is(0, "select")) {
            CqlLimits.limit(tokens, sink);
            if (table != null) {
                CqlSelect.check(tokens, start - 1, table, sink);
            }
        } else {
            CqlWrite.check(tokens, end, table, sink);
        }
    }

    private Sink at(Path file, int line) {
        Set<Kind> reported = EnumSet.noneOf(Kind.class);
        return (kind, detail) -> {
            if (reported.add(kind)) {
                findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(file, line, detail));
            }
        };
    }
}
