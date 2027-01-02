package ru.akvine.zond.models;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.support.privacy.PrivateText;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Находка правила
 *
 * @param confidence насколько анализатор в ней уверен; null - правило не уточнило, действует
 *                   уверенность самого правила
 */
public record Violation(
        ErrorLevel errorLevel, ErrorType errorType, String ruleCode, String ruleName, Path file, int line,
        String message, Confidence confidence, List<Step> steps, FindingEvidence evidence) {

    public Violation(ErrorLevel errorLevel, ErrorType errorType, String ruleCode, String ruleName, Path file,
                     int line, String message, Confidence confidence, List<Step> steps) {
        this(errorLevel, errorType, ruleCode, ruleName, file, line, message, confidence, steps, FindingEvidence.DEFAULT);
    }

    public Violation withEvidence(FindingEvidence proof) {
        return new Violation(errorLevel, errorType, ruleCode, ruleName, file, line, message, confidence, steps, proof);
    }

    public Violation confirmedBySyntax(String fact) {
        return withConfidence(Confidence.CONFIRMED).withEvidence(evidence.withReason(FindingEvidence.Kind.SYNTAX, fact));
    }

    public record Step(Path file, int line, String action, int task) {
        public String describe() {
            return (task == 0 ? "" : "Задача " + task + " · ")
                    + PrivateText.mask(file.getFileName().toString()) + ":" + line + " — " + action;
        }
    }

    public Violation {
        steps = List.copyOf(steps);
    }

    public Violation(ErrorLevel errorLevel, ErrorType errorType, String ruleCode, String ruleName,
                     Path file, int line, String message, Confidence confidence) {
        this(errorLevel, errorType, ruleCode, ruleName, file, line, message, confidence, List.of());
    }

    public Violation withSteps(List<Step> path) {
        return new Violation(errorLevel, errorType, ruleCode, ruleName, file, line, message, confidence, path, evidence);
    }

    public String description() {
        return evidence.relatedRules().isEmpty() ? message
                : message + " Связанные правила · " + String.join(", ", evidence.relatedRules());
    }

    public String reportMessage() {
        String text = description();
        return steps.isEmpty() ? text : text + " Путь ошибки · "
                + steps.stream().map(Step::describe).collect(Collectors.joining(" → "));
    }

    public Violation(
            ErrorLevel errorLevel, ErrorType errorType, String ruleCode, String ruleName, Path file, int line,
            String message) {
        this(errorLevel, errorType, ruleCode, ruleName, file, line, message, null);
    }

    public Violation withConfidence(Confidence value) {
        return new Violation(errorLevel, errorType, ruleCode, ruleName, file, line, message, value, steps, evidence);
    }

    public Violation withMessage(String text) {
        return new Violation(errorLevel, errorType, ruleCode, ruleName, file, line, text, confidence, steps, evidence);
    }

    public Violation withLevel(ErrorLevel level) {
        return new Violation(level, errorType, ruleCode, ruleName, file, line, message, confidence, steps, evidence);
    }

    /**
     * @return уверенность для вывода в отчет: если ее никто не задал, находка считается вероятной
     */
    public Confidence confidenceOrDefault() {
        return confidence == null ? Confidence.PROBABLE : confidence;
    }
}
