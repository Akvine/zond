package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.identifiers.IdentifierLookup;
import ru.akvine.zond.rules.support.identifiers.IdentifierMembers;

import java.util.ArrayList;
import java.util.List;

@Component
public final class IdentifierLookupRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.IDENTIFIER_LOOKUP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет подмену одного идентификатора другим при сравнении, фильтрации и поиске по ключу";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> findings = new ArrayList<>();
        IdentifierMembers members = new IdentifierMembers(ProjectClasses.of(sources));
        for (SourceFile source : sources) {
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                IdentifierLookup lookup = IdentifierLookup.of(call, members);
                if (lookup == null) {
                    continue;
                }
                IdentifierMembers.Mismatch mismatch = members.mismatch(lookup);
                if (mismatch != null && !ConstantValues.isUnreachable(call, null)) {
                    findings.add(finding(source, call, lookup, mismatch));
                }
            }
        }
        return findings;
    }

    public Violation finding(SourceFile file, MethodCallExpr call, IdentifierLookup lookup,
                             IdentifierMembers.Mismatch mismatch) {
        String expected = mismatch.expected().property();
        String actual = mismatch.actual().property();
        String message = "При поиске по " + expected + " используется " + actual + ". У " + mismatch.owner()
                + " есть оба свойства типа " + lookup.kind() + ". Проверьте, по какому идентификатору нужно отбирать записи.";
        Violation risk = violation(file, call.getName(), message)
                .withConfidence(lookup.explicitContract() ? Confidence.PROBABLE : Confidence.SUSPICION);
        if (!explainPaths()) {
            return risk;
        }
        return risk.withSteps(List.of(
                new Violation.Step(file.path(), line(lookup.origin()), "ожидаемый идентификатор " + expected, 0),
                new Violation.Step(file.path(), line(lookup.access().value()), "из объекта получен " + actual, 0),
                new Violation.Step(file.path(), line(call.getName()), "поиск по ключу другого назначения", 0)));
    }

    public static int line(Node node) {
        return node.getBegin().map(position -> position.line).orElse(1);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
