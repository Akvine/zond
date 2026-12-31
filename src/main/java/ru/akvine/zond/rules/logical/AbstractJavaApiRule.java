package ru.akvine.zond.rules.logical;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.support.javaapi.JavaApiChecks;

import java.nio.file.Path;
import java.util.List;

public abstract class AbstractJavaApiRule extends AbstractRule implements ContextRule {
    private final JavaApiChecks.Kind kind;
    private final String code;
    private final String description;

    protected AbstractJavaApiRule(JavaApiChecks.Kind kind, String code, String description) {
        this.kind = kind;
        this.code = code;
        this.description = description;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public List<Violation> check(SourceFile file) {
        return checkContext(new ScanContext(Path.of("."), List.of(file), List.of(), List.of()));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        return JavaApiChecks.of(context).findings(kind).stream()
                .map(item -> violation(item.file(), item.site(), item.message())
                        .withEvidence(FindingEvidence.at(item.site(), FindingEvidence.Kind.SYNTAX, List.of())))
                .toList();
    }
}
