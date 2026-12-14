package ru.akvine.zond.models;

/** Основание вывода без ссылки на AST. Столбец отличает два выражения на одной строке. */
public record FindingEvidence(Kind kind, int column, int endLine, int endColumn, String explanation) {
    public FindingEvidence(Kind kind, int column, String explanation) {
        this(kind, column, 0, 0, explanation);
    }

    public enum Kind {
        RULE, SYNTAX, INDIVIDUAL, FLOW, CALL_CHAIN, PARTIAL, CALIBRATED
    }

    public static final FindingEvidence DEFAULT = new FindingEvidence(Kind.RULE, 0, "");

    public FindingEvidence withReason(Kind basis, String reason) {
        return new FindingEvidence(basis, column, endLine, endColumn,
                explanation.isEmpty() ? reason : explanation + " " + reason);
    }
}
