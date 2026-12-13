package ru.akvine.zond.rules;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.Review;

import java.util.List;

/** Метаданные неизменны. Результаты и контекст принадлежат конкретному запуску проверки. */
public abstract class EnterpriseRule extends AbstractContextRule {
    private final String code;
    private final String description;
    private final ErrorLevel level;
    private final ErrorType type;
    private final Confidence confidence;

    protected EnterpriseRule(String code, String description, ErrorLevel level, ErrorType type, Confidence confidence) {
        this.code = code;
        this.description = description;
        this.level = level;
        this.type = type;
        this.confidence = confidence;
    }

    @Override public String code() { return code; }
    @Override public String description() { return description; }
    @Override public ErrorLevel errorLevel() { return level; }
    @Override public ErrorType errorType() { return type; }
    @Override public Confidence confidence() { return confidence; }

    @Override
    public List<Violation> check(SourceFile file) {
        return checkContext(new ScanContext(file.path(), List.of(file), List.of(), List.of()));
    }

    @Override
    public final List<Violation> checkContext(ScanContext context) {
        Review scan = new Review(context, this, explainPaths());
        inspect(scan);
        return scan.results();
    }

    protected abstract void inspect(Review scan);
}
