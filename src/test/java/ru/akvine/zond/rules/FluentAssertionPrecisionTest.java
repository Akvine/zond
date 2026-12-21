package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.support.LocalTypes;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class FluentAssertionPrecisionTest {
    private static final String CASES = """
            import static org.assertj.core.api.Assertions.assertThat;
            import java.util.*;
            import java.time.Duration;
            class Checks {
                public void verify(Map<String, String> row, List<String> queries, List<Duration> pauses) {
                    assertThat(row).containsEntry("id", "3").containsEntry("street", "Main");
                    assertThat(queries).contains("insert", "select").hasSize(2);
                    assertThat(queries).contains("insert").contains("select");
                    assertThat(pauses).hasSize(3).allSatisfy(p -> assertThat(p.toMillis()).isBetween(1L, 20L));
                    " SELECT ".trim();
                    Duration.ofSeconds(1).plusMillis(1);
                    queries.forEach(query -> query.trim());
                }
            }
            """;

    @Test
    public void assertJChecksAreNotDiscardedStringOrDurationTransformations(@TempDir Path directory)
            throws IOException, URISyntaxException {
        Path jar = Path.of(Assertions.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.writeString(directory.resolve("Checks.java"), CASES);
        SourceFile source = new FileSystemSourceLoader().load(directory, path -> true, List.of(jar), 1)
                .sources().getFirst();
        List<Violation> findings = new IgnoredResultRule().check(source);
        assertThat(source.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals("hasSize") && call.getBegin().orElseThrow().line == 9)
                .map(call -> LocalTypes.typeOf(call).orElse(""))).containsExactly("ListAssert");
        assertThat(findings).extracting(Violation::line).containsExactly(10, 11, 12);
    }
}
