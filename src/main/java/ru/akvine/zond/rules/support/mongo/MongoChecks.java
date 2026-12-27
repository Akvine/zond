package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Вызывает разбор один раз на снимок и сохраняет только места нарушений и подсказки. */
public final class MongoChecks {
    public enum Kind {
        PROJECTION, COLLISION, PATH, SORT, EMPTY, KEYS, LIMIT, SKIP, STAGE, OPERATOR,
        GROUP_KEY, ACCUMULATOR, COUNT, UNWIND, TERMINAL, UPDATE, REPLACE, IDENTITY, RENAME,
        NUMERIC, MODIFIER, OVERLAP, CURRENT_DATE, ARRAY_FILTER, UPDATE_STAGE, LOGICAL_FILTER,
        MEMBERSHIP, SIZE, REGEX, TYPE, NOT, FILTER_OPERATOR, INDEX, PARTIAL, TTL_KEY, TTL_RANGE,
        UNIQUE_HASH, DOUBLE_HASH, INSERT_ONLY, IGNORED_SKIP, UNBOUNDED,
        POSITIONAL, SLICE, GROUP_NAME, ARRAY_MODIFIER, BIT, NESTED_STAGE, SAMPLE, STAGE_BODY, FILTER_SCOPE,
        MOD, ELEMENT, INDEX_OPTION, INDEX_PLUGIN, BLOCKING_SORT
    }

    @FunctionalInterface
    public interface Sink {
        public void report(Kind kind, String detail);
    }

    public record Finding(Path file, int line, String detail) {
    }

    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private MongoChecks(ScanContext context) {
        for (SourceFile source : context.sources()) {
            MongoJava.inspect(source, this);
            MongoSpring.inspect(source, this);
        }
        for (TextFile file : context.textFiles()) {
            if (file.type() == TextFileType.MONGODB) {
                MongoScript.inspect(file, this);
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        MongoChecks checks = context.indexes().module(MongoChecks.class, () -> new MongoChecks(context));
        for (Finding finding : checks.findings.getOrDefault(kind, List.of())) {
            scan.report(finding.file(), finding.line(), finding.detail());
        }
    }

    public Sink at(SourceFile file, Node site) {
        return at(file.path(), site.getBegin().map(position -> position.line).orElse(1));
    }

    public Sink at(Path file, int line) {
        return (kind, detail) -> findings.computeIfAbsent(kind, key -> new ArrayList<>())
                .add(new Finding(file, line, detail));
    }
}
