package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;

import accuracy.OrderQueries;
import accuracy.OrderQueries.OrderRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ValueWithoutDefaultRule;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.PureCallResultIgnoredRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.services.ConfidenceCalibration.Label;
import ru.akvine.zond.services.ConfidenceCalibration.Metrics;

/** Контрольный набор независим от отзывов пользователя и не участвует в калибровке. */
public class AccuracyMatrixTest {
    public record Case(String rule, String file, String source, boolean defect) {}
    public record Site(String rule, String file, int line) {}

    public static final List<Case> CASES = List.of(
            new Case("jr:105", "CauseCases", "throw new IllegalStateException(\"direct\", ex);", false),
            new Case("jr:105", "CauseCases", "throw new IllegalStateException(\"alias\", cause);", false),
            new Case("jr:105", "CauseCases", "throw new IllegalStateException(\"lost\");", true),
            new Case("jr:105", "CauseCases", "throw failure;", true),
            new Case("jr:105", "CauseCases", "throw wrapper;", false),
            new Case("jr:105", "CauseCases", "throw new IllegalStateException(\"branchFalse\");", true),
            new Case("jr:63", "OrderQueries", "return repository.findById(id);", false),
            new Case("jr:63", "OrderQueries", "result += repository.findById(id);", true),
            new Case("jr:63", "OrderQueries", "result += repository.findById(current);", false),
            new Case("jr:63", "OrderQueries", "return java.util.Arrays.stream(ids).limit(1).map(repository::findById).sum();", false),
            new Case("jr:136", "ProdClient", "@Value(\"${sample.channel}\")", false),
            new Case("jr:136", "ActiveClient", "@Value(\"${sample.channel}\")", true),
            new Case("jr:323", "SessionCase", "return holder.session().token().length();", true),
            new Case("jr:323", "SessionCase", "return token.length();", false),
            new Case("jr:323", "SessionCase", "return token.length();", true),
            new Case("jr:455", "Calculation", "square(value);", true),
            new Case("jr:455", "SessionCase", "direct();", false));

    @Test
    public void runtimeCallCounts() {
        OrderRepository repository = new OrderRepository();
        int[] ids = {1, 2, 3};
        OrderQueries.first(repository, ids);
        assertThat(repository.calls()).isOne();
        OrderQueries.all(repository, ids);
        assertThat(repository.calls()).isEqualTo(4);
        OrderQueries.singleton(repository, 42);
        assertThat(repository.calls()).isEqualTo(5);
        OrderQueries.limited(repository, ids);
        assertThat(repository.calls()).isEqualTo(6);
    }

    @Test
    public void checkLabelsAtExactSites(@TempDir Path root, TestReporter reporter) throws IOException {
        Path sources = Files.createDirectories(root.resolve("src/main/java/accuracy"));
        Path resources = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.properties"), "spring.application.name=probe");
        Files.writeString(resources.resolve("application-prod.properties"), "sample.channel=orders");
        Map<String, List<String>> lines = new HashMap<>();
        for (String file : CASES.stream().map(Case::file).distinct().toList()) {
            Path path = Files.copy(Path.of("src/test/java/accuracy", file + ".java"), sources.resolve(file + ".java"));
            lines.put(file, Files.readAllLines(path).stream().map(String::strip).toList());
        }
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(new LostExceptionCauseRule(), new PureCallResultIgnoredRule(),
                new AlwaysNullDereferenceRule(), new PossibleNullDereferenceRule(), new RepositoryCallInLoopRule(),
                new ValueWithoutDefaultRule()), (number, count, rule) -> {}, RuleSettings.empty());
        ScanResult result = scanner.scan(root, ScanOptions.defaults().withThreads(4));
        assertThat(result.failedFiles()).isEmpty();
        List<Site> actual = new ArrayList<>();
        for (Violation issue : result.violations()) {
            actual.add(new Site(issue.ruleCode(), issue.file().getFileName().toString(), issue.line()));
        }
        Map<String, Metrics> scores = new TreeMap<>();
        Map<String, Integer> offsets = new HashMap<>();
        List<Site> expected = new ArrayList<>();
        for (Case example : CASES) {
            List<String> file = lines.get(example.file());
            String key = example.file() + "#" + example.rule() + "#" + example.source();
            int start = offsets.getOrDefault(key, 0);
            int index = file.subList(start, file.size()).indexOf(example.source());
            assertThat(index).as(example.toString()).isNotNegative();
            int line = start + index + 1;
            offsets.put(key, line);
            Site site = new Site(example.rule(), example.file() + ".java", line);
            boolean detected = actual.contains(site);
            Label label;
            if (example.defect()) {
                expected.add(site);
                label = detected ? Label.TP : Label.FN;
            } else {
                label = detected ? Label.FP : Label.TN;
            }
            scores.put(example.rule(), scores.getOrDefault(example.rule(), Metrics.ZERO).plus(label));
        }
        scores.forEach((code, score) -> reporter.publishEntry(code, score.toString()
                + " precision=" + score.precision() + " recall=" + score.recall() + " F1=" + score.f1()));
        // Лишняя находка, дубликат и перенос на соседнюю строку также считаются регрессией.
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }
}
