package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.EmptyOptionalAccessRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;
import ru.akvine.zond.services.FindingFilters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalReportPrecisionTest {
    @Test
    public void mergesOnlyTheSameAccessWhenTheDirectProofIsVisible(@TempDir Path root) throws IOException {
        String code = """
                import java.util.Optional;
                class Reader {
                    public String combine(Optional<String> fallback) {
                        Optional<String> value = Optional.empty();
                        return fallback.get() + value.get();
                    }
                }
                """;
        Path java = Files.writeString(root.resolve("Reader.java"), code);
        SourceFile source = RuleTests.parse(java, code);
        OptionalMisuseRule unsafe = new OptionalMisuseRule();
        EmptyOptionalAccessRule certain = new EmptyOptionalAccessRule();
        List<Violation> warnings = unsafe.check(source);
        List<Violation> proven = certain.checkProject(List.of(source));
        assertThat(warnings).hasSize(2);
        assertThat(proven).hasSize(1);
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(unsafe, certain));
        ScanContext context = new ScanContext(root, List.of(source), List.of(), List.of());
        assertThat(filters.select(warnings, context).violations()).hasSize(2);
        List<Violation> all = new ArrayList<>(warnings);
        all.add(proven.getFirst().withConfidence(Confidence.CONFIRMED));
        List<Violation> merged = filters.select(all, context).violations();
        assertThat(merged).hasSize(2);
        assertThat(merged).filteredOn(item -> item.ruleCode().equals(unsafe.code()))
                .singleElement().satisfies(item -> assertThat(item.message()).contains("fallback.get()"));
        Files.writeString(java, code.replace("value.get();", "value.get(); // zond:ignore jr:330"));
        assertThat(filters.select(all, context).violations()).containsExactlyElementsOf(warnings);
    }

    @Test
    public void mergesOnlyFullyExplainedPrivateReadsAfterApplyingSuppressions(@TempDir Path root) throws IOException {
        String code = """
                import java.util.Optional;
                class Reader {
                    private String read(Optional<String> item) { return item.get(); }
                    public String use(boolean choose) {
                        if (choose) { return read(Optional.empty()); }
                        return read(Optional.empty());
                    }
                }
                """;
        Path java = Files.writeString(root.resolve("Reader.java"), code);
        SourceFile source = RuleTests.parse(java, code);
        OptionalMisuseRule unsafe = new OptionalMisuseRule();
        EmptyOptionalAccessRule certain = new EmptyOptionalAccessRule();
        Violation risk = unsafe.check(source).getFirst();
        List<Violation> calls = certain.checkProject(List.of(source)).stream()
                .map(item -> item.withConfidence(Confidence.CONFIRMED)).toList();
        assertThat(calls).hasSize(2);
        assertThat(risk.evidence().origins()).hasSize(2);
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(unsafe, certain));
        ScanContext context = new ScanContext(root, List.of(source), List.of(), List.of());
        assertThat(filters.select(List.of(risk), context).violations()).containsExactly(risk);
        assertThat(filters.select(List.of(risk, calls.getFirst()), context).violations()).hasSize(2);
        List<Violation> all = List.of(risk, calls.getFirst(), calls.getLast());
        assertThat(filters.select(all, context).violations()).extracting(Violation::ruleCode)
                .containsExactly(certain.code(), certain.code());
        assertThat(filters.select(List.of(risk, calls.getFirst().withConfidence(Confidence.PROBABLE),
                calls.getLast()), context).violations()).hasSize(3);
        Files.writeString(java, code.replace("if (choose) { return read(Optional.empty()); }",
                "if (choose) { return read(Optional.empty()); } // zond:ignore jr:330"));
        assertThat(filters.select(all, context).violations()).extracting(Violation::ruleCode)
                .containsExactly(unsafe.code(), certain.code());
    }

    @Test
    public void oneKnownFailureDoesNotExplainCallsWithUncertainArguments(@TempDir Path root) throws IOException {
        String code = """
                import java.util.Optional;
                class Reader {
                    private String read(Optional<String> item) { return item.get(); }
                    public String use(boolean choose, Optional<String> other) {
                        if (choose) { return read(Optional.empty()); }
                        return read(other);
                    }
                }
                """;
        Path java = Files.writeString(root.resolve("Reader.java"), code);
        SourceFile source = RuleTests.parse(java, code);
        OptionalMisuseRule unsafe = new OptionalMisuseRule();
        EmptyOptionalAccessRule certain = new EmptyOptionalAccessRule();
        List<Violation> all = new ArrayList<>(unsafe.check(source));
        all.addAll(certain.checkProject(List.of(source)).stream()
                .map(item -> item.withConfidence(Confidence.CONFIRMED)).toList());
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(unsafe, certain));
        ScanContext context = new ScanContext(root, List.of(source), List.of(), List.of());
        assertThat(filters.select(all, context).violations()).extracting(Violation::ruleCode)
                .containsExactly(unsafe.code(), certain.code());
    }
}
