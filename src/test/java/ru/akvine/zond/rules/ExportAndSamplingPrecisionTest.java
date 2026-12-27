package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RandomPickWithRetryRule;
import ru.akvine.zond.rules.performance.TextFileAssembledInStringRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ExportAndSamplingPrecisionTest {
    private static final String EXPORT = """
            import java.nio.file.*;
            import java.util.*;
            class Index {
                public void write(Path path, List<String> rows) throws Exception {
                    StringBuilder csv = new StringBuilder();
            """;
    private static final String FILL = "for (String row : rows) { csv.append(row).append('\\n'); }";
    private static final String SAMPLE = """
            import java.util.*;
            class Draw {
                public void run(Random random, List<String> rows, int limit, int bound) {
                    Set<Integer> selected = new HashSet<>();
                    Set<String> names = new HashSet<>();
            """;

    @Test
    public void fileMaterializationIncludesImplicitEncodingAndDirectCharSequences() {
        for (String finish : List.of("Files.writeString(path, csv.toString());",
                "Files.writeString(path, csv, java.nio.charset.StandardCharsets.UTF_8);",
                "String ready = csv.toString(); java.nio.file.Files.writeString(path, ready);",
                "Files.writeString(path, String.join(\"\\n\", rows));")) {
            assertThat(exports(FILL + finish)).as(finish).singleElement().satisfies(issue ->
                    assertThat(issue.message()).contains("Writer").doesNotContain("накопитель, строка и ее байты"));
        }
    }

    @Test
    public void aPreviousOrDiscardedSnapshotDoesNotContainFutureRows() {
        for (String source : List.of(
                "Files.writeString(path, csv.toString());" + FILL,
                "String ready = csv.toString();" + FILL + "Files.writeString(path, ready);",
                FILL + "String ready = csv.toString(); ready = header(); Files.writeString(path, ready);",
                FILL + "csv.setLength(0); Files.writeString(path, csv);",
                "for (String row : rows) { csv.setLength(0); csv.append(row); Files.writeString(path, csv); }",
                "Files.writeString(path, String.join(\"\\n\", \"title\", \"subtitle\"));",
                "if (rows.isEmpty()) { " + FILL + " } else { Files.writeString(path, csv); }",
                "csv.toString().getBytes();" + FILL,
                FILL + "csv.setLength(0); csv.toString().getBytes();")) {
            assertThat(exports(source)).as(source).isEmpty();
        }
    }

    @Test
    public void recognizesStaticImportAndRejectsADifferentFilesType() {
        String body = FILL + "Files.writeString(path, csv.toString()); } }";
        String shadow = "class Files { public static void writeString(Path p, String s) {} }";
        assertThat(RuleTests.check(new TextFileAssembledInStringRule(), EXPORT + body + shadow)).isEmpty();
        String imported = "import static java.nio.file.Files.writeString;\n" + EXPORT + body.replace("Files.", "");
        assertThat(RuleTests.check(new TextFileAssembledInStringRule(), imported)).hasSize(1);
    }

    @Test
    public void uniqueDrawsRetryImplicitlyWhenExitDependsOnSetSize() {
        for (String body : List.of(
                "while (selected.size() < limit) { selected.add(random.nextInt(bound)); }",
                "while (limit > selected.size()) { int id = random.nextInt(bound); selected.add(id); }",
                "do { names.add(rows.get(random.nextInt(rows.size()))); } while (names.size() < limit);",
                "for (; selected.size() < limit; ) { selected.add(random.nextInt(3, bound)); }")) {
            assertThat(samples(body)).as(body).hasSize(1);
        }
    }

    @Test
    public void unrelatedRandomAndBoundedSamplingDoNotIndicateRetries() {
        for (String body : List.of(
                "for (int i = 0; i < limit; i++) { selected.add(random.nextInt(bound)); }",
                "while (names.size() < limit) { selected.add(random.nextInt(bound)); names.add(read()); }",
                "while (selected.size() < limit) { int n = random.nextInt(bound); selected.add(read()); }",
                "int tries = 0; while (selected.size() < limit && tries++ < 10) { selected.add(random.nextInt(bound)); }",
                "while (selected.size() < limit) { selected.add(random.nextInt(bound)); break; }",
                "List<Integer> counts = new ArrayList<>(); while (counts.size() < limit) { counts.add(random.nextInt(bound)); }",
                "while (selected.size() < 1) { selected.add(random.nextInt(bound)); }")) {
            assertThat(samples(body)).as(body).isEmpty();
        }
    }

    private List<Violation> exports(String body) {
        return RuleTests.check(new TextFileAssembledInStringRule(), EXPORT + body + " } }");
    }

    private List<Violation> samples(String body) {
        return RuleTests.check(new RandomPickWithRetryRule(), SAMPLE + body + " } }");
    }
}
