package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.ParserSession;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.logical.NarrowingCastRule;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

public class DataSizeConversionPrecisionTest {
    private static final String HEADER = "import org.springframework.util.unit.DataSize;\nclass Example {\n";
    private final NarrowingCastRule rule = new NarrowingCastRule();

    public record Conversion(String method, ToLongFunction<DataSize> execute) {
    }

    public record Width(String name, long minimum, long maximum) {
        public boolean fits(long value) {
            return value >= minimum && value <= maximum;
        }
    }

    @Test
    public void agreesWithSpringForPositiveAndNegativeValuesAroundEveryNarrowingBoundary() {
        List<Conversion> conversions = List.of(new Conversion("toBytes", DataSize::toBytes),
                new Conversion("toKilobytes", DataSize::toKilobytes), new Conversion("toMegabytes", DataSize::toMegabytes),
                new Conversion("toGigabytes", DataSize::toGigabytes), new Conversion("toTerabytes", DataSize::toTerabytes));
        List<Width> widths = List.of(new Width("byte", Byte.MIN_VALUE, Byte.MAX_VALUE),
                new Width("short", Short.MIN_VALUE, Short.MAX_VALUE), new Width("int", Integer.MIN_VALUE, Integer.MAX_VALUE));
        StringBuilder source = new StringBuilder(HEADER);
        List<Integer> expected = new ArrayList<>();
        int line = 2;
        for (Width width : widths) {
            long scale = 1;
            for (Conversion conversion : conversions) {
                for (long bytes : boundaries(width, scale)) {
                    line++;
                    long result = conversion.execute().applyAsLong(DataSize.ofBytes(bytes));
                    if (!width.fits(result)) {
                        expected.add(line);
                    }
                    String literal = bytes == Long.MIN_VALUE ? "Long.MIN_VALUE" : bytes + "L";
                    source.append("public ").append(width.name()).append(" value").append(line)
                            .append("(){return (").append(width.name()).append(") DataSize.ofBytes(")
                            .append(literal).append(").").append(conversion.method()).append("();}\n");
                }
                scale *= 1024;
            }
        }
        assertThat(RuleTests.lines(rule, source.append("}").toString())).containsExactlyElementsOf(expected);
    }

    public List<Long> boundaries(Width width, long scale) {
        List<Long> result = new ArrayList<>(List.of(Long.MIN_VALUE, Long.MAX_VALUE, -1L, 0L, 1L));
        if (width.maximum() + 2 < Long.MAX_VALUE / scale) {
            long first = (width.maximum() + 1) * scale;
            long last = width.minimum() * scale;
            result.addAll(List.of(first - 1, first, first + 1, last, last - scale + 1, last - scale));
        }
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"1GB", "2GB", "-2GB", "-3GB", "2147483647B", "-2147483649B", "1KB", "1TB"})
    public void parseAndLocalAliasesKeepTheSameRangeAsSpring(String literal) {
        String code = HEADER + """
                public int value() {
                    DataSize input = DataSize.parse("%s");
                    DataSize copy = input;
                    return (int) copy.toBytes();
                }
                }
                """.formatted(literal);
        long value = DataSize.parse(literal).toBytes();
        assertThat(RuleTests.lines(rule, code)).hasSize((int) value == value ? 0 : 1);
    }

    @Test
    public void onlyTrustsKnownTypesAndPreservesTheTargetWidth() {
        assertThat(RuleTests.lines(rule, HEADER + """
                public int unknown(DataSize size) { return (int) size.toBytes(); }
                public int bounded(DataSize size) { return (int) size.toTerabytes(); }
                public short narrower(DataSize size) { return (short) size.toTerabytes(); }
                public int fromGigabytes() { return (int) DataSize.ofGigabytes(2).toBytes(); }
                public int fromBytes(int limit) { return (int) DataSize.ofBytes(limit).toBytes(); }
                public int unknown(String size) { return (int) DataSize.parse(size).toBytes(); }
                }
                """)).containsExactly(3, 5, 6, 8);
        assertThat(RuleTests.lines(rule, """
                import another.DataSize;
                class Sample { public int value(DataSize size) { return (int) size.toBytes(); } }
                """)).isEmpty();
        assertThat(RuleTests.lines(rule, """
                class DataSize { public int toBytes() { return 7; } }
                class Sample { public int value(DataSize size) { return (int) size.toBytes(); } }
                """)).isEmpty();
    }

    @Test
    public void aMissingReturnTypeCanBeIdentifiedByItsDescriptorButAnEstimatedLibraryRemainsTentative(
            @TempDir Path root) throws IOException, URISyntaxException {
        Path library = library(root);
        Path project = Files.createDirectories(root.resolve("client"));
        Files.writeString(project.resolve("Sample.java"), """
                import demo.Limits;
                class Sample {
                    private final Limits api = new Limits();
                    public int value() { return (int) api.limit().toBytes(); }
                }
                """);
        ParserSession.run(() -> {
            for (boolean exact : List.of(true, false)) {
                ModuleClasspath.Scope scope = new ModuleClasspath.Scope(List.of(library), List.of(project),
                        exact ? Set.of() : Set.of(library));
                ModuleClasspath modules = new ModuleClasspath(Map.of(project, scope));
                SourceFile source = new FileSystemSourceLoader().load(project, path -> true, List.of(), 1, modules)
                        .sources().getFirst();
                MethodCallExpr call = source.unit().findFirst(MethodCallExpr.class, c -> c.getNameAsString().equals("limit"))
                        .orElseThrow();
                assertThat(BytecodeContracts.declaredReturn(call))
                        .contains(new BytecodeContracts.DeclaredReturn(DataSize.class.getName(), exact));
                List<Violation> warnings = rule.check(source);
                assertThat(warnings).hasSize(1);
                if (exact) {
                    assertThat(warnings.getFirst().confidence()).isNotEqualTo(Confidence.SUSPICION);
                } else {
                    assertThat(warnings.getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
                    assertThat(warnings.getFirst().evidence().kind()).isEqualTo(FindingEvidence.Kind.PARTIAL);
                }
            }
            return null;
        });
    }

    public Path library(Path root) throws IOException, URISyntaxException {
        Path source = root.resolve("Limits.java");
        Files.writeString(source, """
                package demo;
                public class Limits {
                    public org.springframework.util.unit.DataSize limit() { return null; }
                }
                """);
        Path spring = Path.of(DataSize.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "-classpath", spring.toString(), "-d", root.toString(), source.toString());
        assertThat(status).isZero();
        Path jar = root.resolve("client-api.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("demo/Limits.class"));
            Files.copy(root.resolve("demo/Limits.class"), output);
            output.closeEntry();
        }
        return jar;
    }
}
