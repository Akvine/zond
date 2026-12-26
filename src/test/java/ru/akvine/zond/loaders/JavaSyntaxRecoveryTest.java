package ru.akvine.zond.loaders;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.models.JavaParseDiagnostic;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaSyntaxRecoveryTest {
    private static final String FIELD = "    private Map<String, `MessageGateIntegrationClient`> messageGateIntegrationClientMap;";
    private static final String VALID_MARKERS = "    // `example`\n"
            + "    /* `block` */ char tick = '`';\n"
            + "    String value = \"before \\\" `quoted`\";\n"
            + "    String doc = \"\"\"\n        `snippet`\n        \"\"\";\n";

    @TempDir
    public Path root;

    @Test
    public void preservesPositionsAndSourceTextAndReportsTheInvalidGenericArgument() throws IOException {
        Path file = root.resolve("Mail.java");
        for (String end : List.of("\n", "\r\n", "\r")) {
            String code = String.join(end, "class Mail {", FIELD, "    public void send() {}", "}");
            Files.writeString(file, code);
            for (boolean incremental : List.of(false, true)) {
                FileSystemSourceLoader loader = new FileSystemSourceLoader();
                ReflectionTestUtils.setField(loader, "incremental", incremental);
                LoadResult result = loader.load(root, path -> true, List.of(), 3);
                assertThat(result.failedFiles()).isEmpty();
                assertThat(result.diagnostics()).singleElement().satisfies(problem -> {
                    assertThat(problem.file()).isEqualTo(file);
                    assertThat(problem.recovered()).isTrue();
                    assertThat(problem.line()).isEqualTo(2);
                    assertThat(problem.column()).isEqualTo(25);
                    assertThat(problem.message()).contains("обратные кавычки", "частичного анализа")
                            .doesNotContain("MessageGateIntegrationClient");
                });
                SourceFile source = result.sources().getFirst();
                CompilationUnit unit = source.unit();
                assertThat(unit.getStorage().orElseThrow().getPath()).isEqualTo(file);
                assertThat(unit.getTokenRange()).isEmpty();
                assertThat(unit.containsData(FileSystemSourceLoader.TYPE_SOLVER)).isTrue();
                ClassOrInterfaceType client = source.nodesOf(ClassOrInterfaceType.class).stream()
                        .filter(type -> type.getNameAsString().equals("MessageGateIntegrationClient"))
                        .findFirst().orElseThrow();
                assertThat(client.getBegin().orElseThrow().column).isEqualTo(26);
                assertThat(client.getEnd().orElseThrow().column).isEqualTo(53);
                assertThat(unit.getType(0).getFields().getFirst().getVariable(0).getName().getBegin()
                        .orElseThrow().column).isEqualTo(FIELD.indexOf("messageGateIntegrationClientMap") + 1);
                assertThat(source.nodesOf(MethodDeclaration.class).getFirst().getBegin().orElseThrow().line)
                        .isEqualTo(3);
                assertThat(Files.readString(file)).isEqualTo(code);
            }
        }
    }

    @Test
    public void onlyTouchesTheIdentifierAtTheLexerErrorAndLeavesValidQuotedTextAlone() throws IOException {
        Path file = root.resolve("Client.java");
        String header = "class Client {\n" + VALID_MARKERS;
        Files.writeString(file, header + "}");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        LoadResult clean = loader.load(file);
        assertThat(clean.diagnostics()).isEmpty();
        assertThat(clean.failedFiles()).isEmpty();

        Files.writeString(file, header + "\tList<`Сервис`> clients;\n}");
        LoadResult result = loader.load(file);
        assertThat(result.diagnostics()).singleElement().satisfies(problem -> {
            assertThat(problem.recovered()).isTrue();
            assertThat(problem.column()).isEqualTo(7);
        });
        SourceFile source = result.sources().getFirst();
        assertThat(source.nodesOf(StringLiteralExpr.class).getFirst().getValue()).contains("`quoted`");
        assertThat(source.nodesOf(TextBlockLiteralExpr.class).getFirst().getValue()).contains("`snippet`");
        assertThat(source.text()).contains("`example`", "`block`", "'`'", "List<Сервис>");
    }

    @Test
    public void invalidOrAmbiguousInputStaysFailedAndDoesNotExposeSourceSnippets() throws IOException {
        Path file = root.resolve("Broken.java");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        for (String declaration : List.of(
                "List<`SecretValue> missing;",
                "List<`SecretValue.name`> qualified;",
                "`int` SecretValue;",
                "`SecretValue`joined;",
                "List<`SecretValue`> value; int damage = ;",
                "List<`SecretValue`> first; List<`Second`> second;",
                "String value = \"\\u0041\"; List<`SecretValue`> value;",
                "String value = \"unterminated `SecretValue`;",
                "/* unclosed `SecretValue`",
                "void run() { int SecretValue = ; }")) {
            Files.writeString(file, "class Broken {\n  " + declaration + "\n}");
            LoadResult failed = loader.load(file);
            assertThat(failed.failedFiles()).as(declaration).containsExactly(file);
            assertThat(failed.sources()).isEmpty();
            assertThat(failed.diagnostics()).singleElement().satisfies(problem -> {
                assertThat(problem.file()).isEqualTo(file);
                assertThat(problem.recovered()).isFalse();
                assertThat(problem.message()).isNotBlank().doesNotContain("SecretValue", "unterminated");
            });
        }
        assertThat(loader.cacheHits()).isZero();
    }

    @Test
    public void avoidsCachingRecoveredTreesAndRequiresADiagnosticChannel() throws IOException {
        Path path = Files.writeString(root.resolve("Mail.java"), "class Mail {" + FIELD + "}");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        JavaParser parser = new JavaParser(loader.configuration());
        ProjectTypeSolver types = new ProjectTypeSolver(List.of());
        assertThat(loader.parse(path, parser, types.solver(), true)).isEmpty();
        LoadResult first = loader.load(path);
        LoadResult second = loader.load(path);
        assertThat(first.diagnostics()).hasSize(1).isEqualTo(second.diagnostics());
        assertThat(first.sources().getFirst().unit()).isNotSameAs(second.sources().getFirst().unit());
        assertThat(loader.cacheHits()).isZero();

        Files.writeString(path, "class Mail {" + FIELD.replace('`', ' ') + "}");
        assertThat(loader.load(path).diagnostics()).isEmpty();
        assertThat(loader.cacheHits()).isZero();
        assertThat(loader.load(path).diagnostics()).isEmpty();
        assertThat(loader.cacheHits()).isOne();
        Files.writeString(path, "class Mail {" + FIELD + "}");
        assertThat(loader.load(path).diagnostics()).isEqualTo(first.diagnostics());
        assertThat(loader.cacheHits()).isOne();
    }

    @Test
    public void combinesOrderedDiagnosticsFromPrimaryAndDeferredFiles() throws IOException {
        Path src = Files.createDirectories(root.resolve("src"));
        Path mirror = Files.createDirectories(root.resolve("build/mirror/src"));
        Path broken = Files.writeString(src.resolve("Bad.java"), "class Bad {\n int a = ;\n}");
        Path copy = Files.copy(broken, mirror.resolve("Bad.java"));
        Path mail = Files.writeString(src.resolve("Mail.java"), "class Mail {\n" + FIELD + "\n}");
        Path valid = Files.writeString(src.resolve("Other.java"), "class Other {}");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        for (int threads : List.of(1, 4)) {
            LoadResult result = loader.load(root, path -> true, List.of(), threads);
            assertThat(result.sources()).extracting(SourceFile::path).containsExactly(mail, valid);
            assertThat(result.failedFiles()).containsExactly(copy, broken);
            assertThat(result.diagnostics()).extracting(JavaParseDiagnostic::file).containsExactly(copy, broken, mail);
            assertThat(result.diagnostics()).extracting(JavaParseDiagnostic::recovered).containsExactly(false, false, true);
            assertThat(result.diagnostics()).allSatisfy(issue -> assertThat(issue.line()).isEqualTo(2));
        }
    }

    @Test
    public void reportsUnreadableOrCorruptFilesWithoutAPartialTree() throws IOException {
        Path missing = root.resolve("Missing.java");
        Path corrupt = root.resolve("Corrupt.java");
        byte[] content = ("class Corrupt { " + FIELD + " } // x").getBytes(StandardCharsets.UTF_8);
        content[content.length - 1] = (byte) 0xff;
        Files.write(corrupt, content);
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        LoadResult result = loader.parseFiles(List.of(corrupt, missing), new ProjectTypeSolver(List.of()).solver(), 2);
        assertThat(result.failedFiles()).containsExactly(corrupt, missing);
        assertThat(result.diagnostics()).extracting(JavaParseDiagnostic::file).containsExactly(corrupt, missing);
        assertThat(result.diagnostics()).allSatisfy(problem -> assertThat(problem.recovered()).isFalse());
    }

    @Test
    public void parsesOneIntactJavaUnitBetweenZeroFilledRangesWithoutChangingTheFile() throws IOException {
        Path file = root.resolve("Padded.java");
        String text = "\0".repeat(3177) + "public class Padded {\r\n    public int get() { return 7; }\r\n}\r\n"
                + "\0".repeat(602367);
        Files.writeString(file, text);
        for (boolean incremental : List.of(false, true)) {
            FileSystemSourceLoader loader = new FileSystemSourceLoader();
            ReflectionTestUtils.setField(loader, "incremental", incremental);
            LoadResult result = loader.load(root, path -> true, List.of(), 2);
            assertThat(result.failedFiles()).isEmpty();
            assertThat(result.diagnostics()).singleElement().satisfies(diagnostic -> {
                assertThat(diagnostic.recovered()).isTrue();
                assertThat(diagnostic.message()).contains("нулев").doesNotContain("return 7");
            });
            CompilationUnit unit = result.sources().getFirst().unit();
            assertThat(unit.getStorage().orElseThrow().getPath()).isEqualTo(file.toAbsolutePath());
            assertThat(unit.getType(0).getBegin().orElseThrow().column).isEqualTo(3178);
            MethodDeclaration method = unit.findFirst(MethodDeclaration.class).orElseThrow();
            assertThat(method.getBegin().orElseThrow().line).isEqualTo(2);
            assertThat(method.getBegin().orElseThrow().column).isEqualTo(5);
            assertThat(Files.readString(file)).isEqualTo(text);
        }
    }

    @Test
    public void acceptsCompactDeclarationsWithStructureEvenWhenPaddingDominates() throws IOException {
        Path file = root.resolve("Padded.java");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        for (String code : List.of("package api; public interface Padded {}", "record Padded(long id) {}",
                "enum Padded { YES, NO }", "class Padded { int value; }")) {
            Files.writeString(file, "\0".repeat(256) + code + "\0".repeat(300));
            LoadResult result = loader.load(root);
            assertThat(result.failedFiles()).as(code).isEmpty();
            assertThat(result.diagnostics()).singleElement().satisfies(issue -> assertThat(issue.recovered()).isTrue());
        }
    }

    @Test
    public void acceptsTrailingPaddingButRefusesEmptyOrInternallyDamagedSources() throws IOException {
        Path file = root.resolve("Padded.java");
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        Files.writeString(file, "class Padded {}\0\0");
        assertThat(loader.load(root).diagnostics()).singleElement()
                .satisfies(diagnostic -> assertThat(diagnostic.recovered()).isTrue());
        for (String invalid : List.of("\0".repeat(200) + "class Fragment {}" + "\0".repeat(200),
                "\0\0", "\0  \r\n\0", "\0class A {}\0class B {}",
                "\0class Padded { public int value = ; }", "\0// nothing here\n\0", "\0class A { int \0x; }")) {
            Files.writeString(file, invalid);
            LoadResult result = loader.load(root);
            assertThat(result.failedFiles()).containsExactly(file);
            assertThat(result.sources()).isEmpty();
            assertThat(result.diagnostics()).allSatisfy(issue -> assertThat(issue.recovered()).isFalse());
        }
    }
}
