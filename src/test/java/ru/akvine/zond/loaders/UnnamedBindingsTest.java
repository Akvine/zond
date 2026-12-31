package ru.akvine.zond.loaders;

import com.github.javaparser.ast.expr.SimpleName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.codesmell.UnusedLocalVariableRule;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class UnnamedBindingsTest {
    @TempDir
    private Path root;

    public int compile(Path file) {
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        return ToolProvider.getSystemJavaCompiler().run(null, null, diagnostics, "-proc:none",
                "--enable-preview", "--release", Integer.toString(Runtime.version().feature()),
                "-d", root.toString(), file.toString());
    }

    @Test
    public void preservesUnnamedBindingsAndTheirPositionsInNormalAndCachedTrees() throws IOException {
        String source = """
                import java.util.List;
                import java.util.function.BiFunction;

                public class Bindings {
                    public record Pair(Object first, Object second) {}
                    public String run(Object input, List<String> words) {
                        int _ = words.size();
                        int _ = words.hashCode();
                        for (String _ : words) { words.size(); }
                        for (int _ = 1; words.isEmpty();) { break; }
                        BiFunction<String, String, String> join = (_, _) -> "fixed";
                        try (AutoCloseable _ = () -> {}) {
                            if (input instanceof Pair(String _, Object _)) {
                                return join.apply("one", "two");
                            }
                        } catch (Exception _) { return "handled"; }
                        return switch (input) {
                            case Integer _ -> "number";
                            case String _ -> "text";
                            default -> "other";
                        };
                    }
                }
                """;
        Path file = Files.writeString(root.resolve("Bindings.java"), source);
        assertThat(compile(file)).isZero();
        for (boolean incremental : List.of(true, false)) {
            FileSystemSourceLoader loader = new FileSystemSourceLoader();
            ReflectionTestUtils.setField(loader, "incremental", incremental);
            for (int pass = 0; pass < 2; pass++) {
                LoadResult result = loader.load(file);
                assertThat(result.failedFiles()).isEmpty();
                assertThat(result.diagnostics()).isEmpty();
                assertThat(result.sources()).singleElement();
                SourceFile loaded = result.sources().getFirst();
                assertThat(loaded.unit().getStorage().orElseThrow().getPath()).isEqualTo(file);
                assertThat(loaded.nodesOf(SimpleName.class))
                        .filteredOn(name -> "_".equals(name.getIdentifier())).hasSize(12)
                        .allSatisfy(name -> {
                            assertThat(UnnamedBindings.allowed(name)).isTrue();
                            int line = name.getBegin().orElseThrow().line;
                            int column = name.getBegin().orElseThrow().column;
                            assertThat(source.lines().toList().get(line - 1).charAt(column - 1)).isEqualTo('_');
                        });
                assertThat(new UnusedLocalVariableRule().check(loaded)).isEmpty();
            }
            assertThat(loader.cacheHits()).isEqualTo(incremental ? 1 : 0);
        }
        assertThat(Files.readString(file)).isEqualTo(source);
    }

    @Test
    public void rejectsAnUnderscoreUsedAsAValueMemberOrFormalMethodParameter() throws IOException {
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        Path file = root.resolve("Broken.java");
        for (String item : List.of("private int _ = 1;", "public void invoke(int _) {}",
                "public void invoke() { int _; }", "public int read() { int _ = 8; return _; }",
                "public void _() {}", "public void bad() { int _ = 4; int value = ; }")) {
            Files.writeString(file, "class Broken { " + item + " }");
            assertThat(compile(file)).as(item).isNotZero();
            LoadResult result = loader.load(file);
            assertThat(result.failedFiles()).as(item).containsExactly(file);
            assertThat(result.sources()).isEmpty();
        }
        assertThat(loader.cacheHits()).isZero();
    }
}
