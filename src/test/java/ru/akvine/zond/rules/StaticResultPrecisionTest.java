package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.StaticOverloads;
import ru.akvine.zond.rules.support.Types;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class StaticResultPrecisionTest {
    public static final String SOURCES = """
            import static org.assertj.core.api.Assertions.assertThat;
            import java.util.*;
            class Checks {
                private final String key = "name";
                public String value(int number) {
                    return Integer.toString(number);
                }
                public void verify(String input, int number, List<String> queries,
                                   List<Integer> ids, Map<String, Integer> index) {
                    assertThat(input).isNotBlank();
                    assertThat(number).isPositive();
                    assertThat(value(number)).isNotNull();
                    assertThat(input.length()).isGreaterThan(0);
                    assertThat(this.key).isNotEmpty();
                    assertThat(input.trim().length()).isEqualTo(number);
                    assertThat(queries).contains("insert");
                    assertThat(ids).contains(2);
                    assertThat(index).containsKey("x");
                    assertThat(queries.get(0)).isNotBlank();
                    assertThat((String) null).isNull();
                    assertThat("prefix-" + number).isNotEmpty();
                }
            }
            class Local {
                public Integer assertThat(String input) {
                    return input.length();
                }
                public int check(String input) {
                    return assertThat(input).intValue();
                }
            }
            """;

    public List<MethodCallExpr> calls(Path directory) throws URISyntaxException, IOException {
        Path jar = Path.of(Assertions.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.writeString(directory.resolve("Checks.java"), SOURCES);
        SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(jar), 1)
                .sources().getFirst();
        return source.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals("assertThat")).toList();
    }

    @Test
    public void preservesReturnTypesIncludingGenericBindingsAndLocalShadowing(@TempDir Path directory)
            throws IOException, URISyntaxException {
        List<String> expected = calls(directory).stream()
                .map(MethodCallExpr::calculateResolvedType)
                .map(ResolvedType::describe).toList();
        List<MethodCallExpr> calls = calls(directory);
        assertThat(calls).hasSize(13);
        assertThat(expected.get(0)).contains("StringAssert");
        assertThat(expected.get(1)).contains("IntegerAssert");
        assertThat(expected.get(6)).contains("ListAssert", "java.lang.String");
        assertThat(expected.get(7)).contains("ListAssert", "java.lang.Integer");
        assertThat(expected.getLast()).isEqualTo("java.lang.Integer");
        assertThat(calls.stream().map(StaticOverloads::result).map(ResolvedType::describe))
                .containsExactlyElementsOf(expected);
        assertThat(calls.stream().map(Types::resolve).map(resolved -> resolved.orElseThrow().describe()))
                .containsExactlyElementsOf(expected);
    }
}
