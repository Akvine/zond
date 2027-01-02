package ru.akvine.zond.models;

import com.github.javaparser.ast.Node;
import java.nio.file.Path;
import java.util.List;

/** Основание вывода без ссылки на AST. Столбец отличает два выражения на одной строке. */
public record FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation,
                              List<Origin> origins, String preferredRule, Kind basis, List<String> relatedRules,
                              FindingContext context) {
    public FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation,
                           List<Origin> origins, String preferredRule, Kind basis, List<String> relatedRules) {
        this(kind, column, endLine, endColumn, explanation, origins, preferredRule, basis, relatedRules,
                FindingContext.DEFAULT);
    }

    public FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation,
                           List<Origin> origins, String preferredRule) {
        this(kind, column, endLine, endColumn, explanation, origins, preferredRule, kind, List.of());
    }

    public FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation, List<Origin> origins) {
        this(kind, column, endLine, endColumn, explanation, origins, "");
    }

    public record Origin(Path file, int line, int column, int endLine, int endColumn) {
        public Origin(Path file, int line) {
            this(file, line, 0, 0, 0);
        }

        public static Origin at(Path file, Node node) {
            return node.getRange().map(range -> new Origin(file, range.begin.line, range.begin.column,
                    range.end.line, range.end.column)).orElseGet(() -> new Origin(file, 0));
        }

        public static Origin of(Violation issue) {
            FindingEvidence proof = issue.evidence();
            return new Origin(issue.file(), issue.line(), proof.column(), proof.endLine(), proof.endColumn());
        }

        public boolean precise() {
            return line > 0 && column > 0 && endLine > 0 && endColumn > 0;
        }

        public Origin withFile(Path target) {
            return new Origin(target, line, column, endLine, endColumn);
        }
    }

    public FindingEvidence {
        origins = List.copyOf(origins);
        relatedRules = List.copyOf(relatedRules);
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

    /** Специализированная проверка описывает тот же дефект на точно таком же участке кода. */
    public FindingEvidence coveredBy(String primary) {
        return new FindingEvidence(kind, column, endLine, endColumn, explanation, origins, primary, basis, relatedRules, context);
    }

    public FindingEvidence withContext(FindingContext value) {
        return value.equals(context) ? this : new FindingEvidence(kind, column, endLine, endColumn, explanation,
                origins, preferredRule, basis, relatedRules, value);
    }

    public FindingEvidence withOrigins(List<Origin> sites) {
        return new FindingEvidence(kind, column, endLine, endColumn, explanation, sites, preferredRule, basis, relatedRules, context);
    }

    public FindingEvidence withExplanation(String text) {
        return new FindingEvidence(kind, column, endLine, endColumn, text, origins, preferredRule, basis, relatedRules, context);
    }

    public FindingEvidence relatedTo(List<String> codes) {
        List<String> merged = java.util.stream.Stream.concat(relatedRules.stream(), codes.stream())
                .distinct().sorted().toList();
        return new FindingEvidence(kind, column, endLine, endColumn, explanation, origins, preferredRule, basis, merged, context);
    }

    public FindingEvidence withKind(Kind basis) {
        return new FindingEvidence(basis, column, endLine, endColumn, explanation, origins, preferredRule, basis, relatedRules, context);
    }

    public FindingEvidence withReason(Kind result, String reason) {
        Kind original = result == Kind.PARTIAL || result == Kind.CALIBRATED ? basis : result;
        return new FindingEvidence(result, column, endLine, endColumn,
                explanation.isEmpty() ? reason : explanation + " " + reason, origins, preferredRule, original, relatedRules, context);
    }
}
