package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.QueryAnalysis;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public final class SimultaneousCopiesRule extends AbstractRule {
    private static final Set<String> COPIES = Set.of("clone", "copyOf", "toArray", "toByteArray",
            "encodeToString", "encode", "formatHex");

    @Override
    public String code() {
        return RuleCodes.SIMULTANEOUS_COPIES_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет одновременное удержание нескольких копий файла, загрузки или неограниченной выборки";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    @Override
    public List<Violation> check(SourceFile source) {
        List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
        if (calls.stream().noneMatch(call -> COPIES.contains(call.getNameAsString()))
                && source.nodesOf(ObjectCreationExpr.class).stream().noneMatch(object ->
                object.getArguments().size() == 1 && object.getType().getNameAsString().endsWith("List"))) {
            return List.of();
        }
        Set<MethodCallExpr> selections = Collections.newSetFromMap(new IdentityHashMap<>());
        for (QueryAnalysis.Selection selection : QueryAnalysis.of(source).selections()) {
            if (selection.all()) {
                selections.add(selection.call());
            }
        }
        Set<BlockStmt> blocks = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : calls) {
            if (selections.contains(call) || PayloadSize.potential(call)) {
                call.findAncestor(BlockStmt.class).ifPresent(blocks::add);
            }
        }
        List<Violation> findings = new ArrayList<>();
        for (BlockStmt block : blocks) {
            for (LivePayloads.Peak peak : new LivePayloads(selections).inspect(block)) {
                if (!TestClasses.isFixture(source, peak.input()) &&
                        !ConstantValues.isUnreachable(peak.copy(), source.unit())) {
                    findings.add(report(source, peak));
                }
            }
        }
        findings.sort(Comparator.comparingInt(Violation::line).thenComparingInt(item -> item.evidence().column()));
        return findings;
    }

    public Violation report(SourceFile file, LivePayloads.Peak peak) {
        Node copy = peak.copy() instanceof MethodCallExpr call ? call.getName() : peak.copy();
        String message = "Одновременно нужны " + peak.representations() + " представления данных из "
                + peak.input().getNameAsString() + "(). Оценка для входа размера N — " + peak.volume()
                + " без накладных расходов. Проверьте лимит размера, потоковую обработку и срок жизни копий.";
        List<FindingEvidence.Origin> evidence = List.of(FindingEvidence.Origin.at(file.path(), peak.input()),
                FindingEvidence.Origin.at(file.path(), peak.lastUse()));
        Violation risk = violation(file, copy, message).withConfidence(Confidence.PROBABLE)
                .withEvidence(FindingEvidence.at(copy, FindingEvidence.Kind.FLOW, evidence));
        if (!explainPaths()) {
            return risk;
        }
        return risk.withSteps(List.of(
                new Violation.Step(file.path(), evidence.getFirst().line(), "чтение данных", 0),
                new Violation.Step(file.path(), risk.line(), "создание копии", 0),
                new Violation.Step(file.path(), evidence.getLast().line(), "исходные данные ещё нужны", 0)));
    }
}
