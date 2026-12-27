package ru.akvine.zond.services;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.loaders.IncrementalJava;
import ru.akvine.zond.loaders.JmixScreenDescriptors;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.ConfigRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.flow.FlowAnalysis;

/** Выбирает область проверки. Только локальные правила получают сокращённый список изменённых файлов. */
public final class RuleEvaluator {
    private final List<ScanContext> parts;
    private final ScanContext perFile;
    private final Set<FlowAnalysis.Kind> requested;
    private final RuleSettings settings;

    public RuleEvaluator(List<ScanContext> parts, ScanContext perFile, List<Rule> rules, RuleSettings settings) {
        this.parts = parts;
        this.perFile = perFile;
        this.requested = AbstractFlowRule.requestedBy(rules);
        this.settings = settings;
        if (requested.contains(FlowAnalysis.Kind.POSSIBLE_NULL_DEREFERENCE)
                || requested.contains(FlowAnalysis.Kind.NULL_ARGUMENT)) {
            parts.forEach(JmixScreenDescriptors::install);
        }
    }

    public List<Violation> evaluate(Rule rule) {
        List<Violation> found = collect(rule);
        if (found.isEmpty()) {
            return List.of();
        }
        Optional<ErrorLevel> level = settings.level(rule.code(), rule.name());
        Confidence confidence = rule.confidence();
        found.replaceAll(issue -> {
            Violation result = issue;
            if (level.isPresent() && issue.errorLevel() != level.get()) {
                result = result.withLevel(level.get());
            }
            if (result.evidence().kind() == FindingEvidence.Kind.RULE) {
                if (result.confidence() != null) {
                    result = result.withEvidence(result.evidence().withKind(FindingEvidence.Kind.INDIVIDUAL));
                } else if (rule instanceof SyntaxRule) {
                    result = result.withEvidence(result.evidence().withKind(FindingEvidence.Kind.SYNTAX));
                }
            }
            return result.confidence() == null ? result.withConfidence(confidence) : result;
        });
        return found;
    }

    public List<Violation> collect(Rule rule) {
        List<Violation> found = new ArrayList<>();
        if (rule instanceof ContextRule contextRule) {
            append(found, contextRule.checkParts(parts));
            if (contextRule.judgesByAbsenceInCode() && parts.size() > 1) {
                return new ArrayList<>(ProjectParts.confirmedByEveryPart(found, parts));
            }
        } else if (rule instanceof ConfigRule configRule) {
            for (ConfigFile file : perFile.configFiles()) {
                append(found, configRule.checkConfig(file));
            }
        } else if (rule instanceof ProjectRule projectRule) {
            for (ScanContext part : parts) {
                append(
                        found,
                        rule instanceof AbstractFlowRule flow
                                ? flow.checkProject(part.sources(), requested)
                                : projectRule.checkProject(part.sources()));
            }
        } else {
            for (SourceFile source : perFile.sources()) {
                append(
                        found,
                        rule instanceof SyntaxRule syntax ? IncrementalJava.check(syntax, source) : rule.check(source));
            }
        }
        return found;
    }

    // Большинство проверок отдельного файла возвращает пустой список.
    public static void append(List<Violation> destination, List<Violation> issues) {
        if (!issues.isEmpty()) {
            destination.addAll(issues);
        }
    }
}
