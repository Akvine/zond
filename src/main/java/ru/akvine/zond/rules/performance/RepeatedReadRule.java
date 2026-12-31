package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

public abstract class RepeatedReadRule extends AbstractRule implements ProjectRule {
    private static final Set<String> BY_KEY = Set.of("findById", "getById", "existsById");

    public abstract boolean acrossMethods();

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> violations = new ArrayList<>();
        ReadPairs pairs = new ReadPairs(sourceFiles);
        pairs.forEach(sourceFiles, acrossMethods(), pair -> violations.add(finding(pair)));
        violations.sort(Comparator.comparing(Violation::file).thenComparingInt(Violation::line));
        return violations;
    }

    public Violation finding(ReadPairs.Pair pair) {
        ReadSource source = pair.second().use().source();
        String guard = pair.guard();
        String condition = guard.isEmpty() ? "" : " Чтение зависит от проверки в " + guard + ".";
        List<String> labels = pair.second().use().key().labels();
        String arguments = labels.isEmpty() ? "с теми же параметрами"
                : (labels.size() == 1 ? "с тем же '" : "с теми же '") + String.join("', '", labels) + "'";
        String message = "'" + title(pair.second().call()) + "' может повторить запрос '" + source.title() + "' "
                + arguments + ", что и '" + title(pair.first().call()) + "' (строка " + pair.first().line() + ")."
                + condition + " Если обновлять данные не требуется, используйте результат первого чтения.";
        Violation result = violation(pair.file(), pair.second().call(), message)
                .withLevel(BY_KEY.contains(source.name()) ? ErrorLevel.INFO : errorLevel())
                .withConfidence(pair.exact() && guard.isEmpty() ? Confidence.PROBABLE : Confidence.SUSPICION);
        if (!explainPaths()) {
            return result;
        }
        return result.withSteps(List.of(
                new Violation.Step(pair.file().path(), pair.first().line(), "Первое чтение через " + title(pair.first().call()), 0),
                new Violation.Step(pair.file().path(), pair.second().line(), "Повторное чтение через " + title(pair.second().call()), 0)));
    }

    public static String title(MethodCallExpr call) {
        return call.getNameAsString() + "(...)";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}
