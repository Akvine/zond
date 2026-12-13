package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.IntSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

/** Метрики относятся только к этим сценариям и только к трём проверяемым видам ошибок. */
class PrecisionCorpusTest {
    private record Issue(Kind kind, int line) { }

    @Test
    void predictionsMatchExceptionsOnJvm(TestReporter reporter) throws IOException {
        List<IntSupplier> examples = List.of(
                PrecisionCases::alias, PrecisionCases::reassigned,
                () -> PrecisionCases.guarded(0), () -> PrecisionCases.checked(0),
                () -> PrecisionCases.linear(4), () -> PrecisionCases.changed(4),
                PrecisionCases::concrete, PrecisionCases::other,
                PrecisionCases::index, PrecisionCases::names,
                PrecisionCases::absent, PrecisionCases::present,
                PrecisionCases::future, PrecisionCases::completed,
                () -> PrecisionCases.viaSum(4, 6), () -> PrecisionCases.shifted(4, 6),
                () -> PrecisionCases.viaPredicate(6, 4), () -> PrecisionCases.updated(6, 4),
                () -> PrecisionCases.stored(7), () -> PrecisionCases.overwritten(7),
                PrecisionCases::receiver, PrecisionCases::distinct,
                PrecisionCases::linked, PrecisionCases::detached,
                () -> PrecisionCases.exceptional(0), () -> PrecisionCases.normal(2),
                PrecisionCases::stride, PrecisionCases::earlyBreak,
                PrecisionCases::rounded, PrecisionCases::precise);
        Set<Issue> actual = new HashSet<>();
        for (IntSupplier example : examples) {
            try {
                example.getAsInt();
            } catch (ArithmeticException | IndexOutOfBoundsException | NoSuchElementException e) {
                int line = Arrays.stream(e.getStackTrace())
                        .filter(frame -> frame.getClassName().equals(PrecisionCases.class.getName()))
                        .findFirst().orElseThrow().getLineNumber();
                Kind kind = e instanceof ArithmeticException ? DIVISION_BY_ZERO
                        : e instanceof IndexOutOfBoundsException ? INDEX_OUT_OF_BOUNDS : EMPTY_OPTIONAL;
                actual.add(new Issue(kind, line));
            }
        }
        assertThat(actual).hasSize(15);

        Path path = Path.of("src/test/java/ru/akvine/zond/rules/PrecisionCases.java");
        var sources = RuleTests.project(Map.of(path.getFileName().toString(), Files.readString(path)));
        long start = System.nanoTime();
        var findings = FlowAnalysis.of(sources).findings(Set.of(DIVISION_BY_ZERO, INDEX_OUT_OF_BOUNDS, EMPTY_OPTIONAL));
        long elapsed = System.nanoTime() - start;
        var predicted = findings.stream().map(FlowAnalysis.Located::finding)
                .map(f -> new Issue(f.kind(), f.node().getBegin().orElseThrow().line)).toList();
        long hits = predicted.stream().distinct().filter(actual::contains).count();
        reporter.publishEntry(Map.of(
                "precision", Double.toString((double) hits / Math.max(1, predicted.size())),
                "recall", Double.toString((double) hits / actual.size()),
                "falsePositives", Long.toString(predicted.size() - hits),
                "analysisNanos", Long.toString(elapsed)));
        assertThat(predicted).containsExactlyInAnyOrderElementsOf(actual);
    }
}
