package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import accuracy.NextCases;
import accuracy.NextCases.OrderRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

public class ExecutionAccuracyTest {
    @TempDir
    public Path root;

    public static Scanner scanner() {
        return new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(new LostExceptionCauseRule(), new RepositoryCallInLoopRule()),
                (number, count, rule) -> {}, RuleSettings.empty());
    }

    @Test
    public void runtimeAndExactExpressionsAgree() throws IOException {
        Path fixture = Files.copy(Path.of("src/test/java/accuracy/NextCases.java"), root.resolve("NextCases.java"));
        int[] values = {1, 2, 3};
        OrderRepository repository = new OrderRepository();
        NextCases.unusedStream(repository, values);
        assertThat(repository.counts()).isEqualTo("reads=0 writes=0");
        NextCases.twoCalls(repository, values);
        assertThat(repository.counts()).isEqualTo("reads=3 writes=3");
        NextCases.twoLines(repository, values);
        assertThat(repository.counts()).isEqualTo("reads=6 writes=6");
        NextCases.handledThrow(repository, values);
        assertThat(repository.counts()).isEqualTo("reads=9 writes=6");
        assertThat(catchThrowable(NextCases::noNestedCause)).isInstanceOf(RuntimeException.class).hasNoCause();
        assertThat(catchThrowable(NextCases::preservedCause)).hasCauseInstanceOf(IllegalStateException.class);

        List<String> lines = Files.readAllLines(fixture);
        ScanResult result = scanner().scan(root, ScanOptions.defaults().withThreads(2));
        assertThat(result.failedFiles()).isEmpty();
        assertThat(result.violations()).hasSize(6);
        List<Violation> calls = result.violations().stream().filter(issue -> issue.ruleCode().equals("jr:63")).toList();
        assertThat(calls).hasSize(5);
        assertThat(calls).extracting(issue -> lines.get(issue.line() - 1).substring(issue.evidence().column() - 1,
                issue.evidence().endColumn())).containsExactlyInAnyOrder(
                "repository.findById(id)", "repository.findById(id)", "repository.findById(id)",
                "repository.save(value)", "repository.save(value)");
        assertThat(calls.stream().map(Violation::line).distinct().count()).isEqualTo(4);
        assertThat(calls.stream().filter(call -> lines.get(call.line() - 1).contains("; repository.save")).count())
                .isEqualTo(2);
        assertThat(result.violations()).filteredOn(v -> v.ruleCode().equals("jr:105"))
                .singleElement().satisfies(v -> assertThat(lines.get(v.line() - 1)).contains("ex.getCause()"));
    }

    @Test
    public void intermediateStepsKeepTheirOwnLocations() throws IOException {
        Files.writeString(root.resolve("Demo.java"), """
                class Demo {
                    OrderRepository repository;
                    public void collect(int[] ids) {
                        for (int id : ids) {
                            decorate(id);
                        }
                    }
                    public void decorate(int id) { fetch(id); }
                    public void fetch(int id) { repository.findById(id); }
                }
                interface OrderRepository { int findById(int id); }
                """);
        Violation issue = scanner().scan(root).violations().getFirst();
        assertThat(issue.evidence().kind()).isEqualTo(FindingEvidence.Kind.CALL_CHAIN);
        assertThat(issue.evidence().origins()).extracting(FindingEvidence.Origin::line).containsExactly(8, 9);
        List<ru.akvine.zond.models.SourceFile> sources =
                new FileSystemSourceLoader().load(root, path -> true, List.of(), 1).sources();
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.register(sources.getFirst());
        coverage.limit(sources.getFirst().unit().getClassByName("Demo").orElseThrow().getMethodsByName("fetch").getFirst(),
                "Ограничение глубины");
        FindingAssessment assessment = new FindingAssessment(coverage, ConfidenceCalibration.EMPTY);
        assertThat(assessment.weigh(issue).evidence().kind()).isEqualTo(FindingEvidence.Kind.PARTIAL);
    }

    @Test
    public void forwardedOrConsumedStreamsRemainVisible() throws IOException {
        Files.writeString(root.resolve("Queries.java"), """
                import java.util.Arrays;
                import java.util.stream.IntStream;
                class Queries {
                    public IntStream later(OrderRepository repository, int[] ids) {
                        return Arrays.stream(ids).map(repository::findById);
                    }
                    public void now(OrderRepository repository, int[] ids) {
                        IntStream first = Arrays.stream(ids).map(i -> repository.findById(i));
                        IntStream last = first;
                        last.sum();
                        IntStream unused = Arrays.stream(ids).map(i -> repository.findById(i));
                        unused.close();
                        for (int id : ids) {
                            try {
                                repository.findById(id);
                                throw new IllegalStateException();
                            } catch (IllegalStateException failure) {
                                break;
                            }
                        }
                    }
                }
                interface OrderRepository { int findById(int id); }
                """);
        assertThat(scanner().scan(root).violations()).extracting(Violation::line).containsExactlyInAnyOrder(5, 8);
    }
}
