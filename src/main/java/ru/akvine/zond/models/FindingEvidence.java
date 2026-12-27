package ru.akvine.zond.models;

import com.github.javaparser.ast.Node;
import java.nio.file.Path;
import java.util.List;

/** Основание вывода без ссылки на AST. Столбец отличает два выражения на одной строке. */
public record FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation, List<Origin> origins) {
    public record Origin(Path file, int line) {}

    public FindingEvidence {
        origins = List.copyOf(origins);
    }

    public FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation) {
        this(kind, column, endLine, endColumn, explanation, List.of());
    }

    public static FindingEvidence at(Node site, Kind kind, List<Origin> origins) {
        return site.getRange().map(range -> new FindingEvidence(kind, range.begin.column, range.end.line,
                range.end.column, "", origins)).orElseGet(() -> new FindingEvidence(kind, 0, 0, 0, "", origins));
    }
    public FindingEvidence(Kind kind, int column, String explanation) {
        this(kind, column, 0, 0, explanation);
    }

    public enum Kind {
        RULE, SYNTAX, INDIVIDUAL, FLOW, CALL_CHAIN, PARTIAL, CALIBRATED
    }

    public static final FindingEvidence DEFAULT = new FindingEvidence(Kind.RULE, 0, "");

    public FindingEvidence withKind(Kind basis) {
        return new FindingEvidence(basis, column, endLine, endColumn, explanation, origins);
    }

    public FindingEvidence withReason(Kind basis, String reason) {
        return new FindingEvidence(basis, column, endLine, endColumn,
                explanation.isEmpty() ? reason : explanation + " " + reason, origins);
    }
}
