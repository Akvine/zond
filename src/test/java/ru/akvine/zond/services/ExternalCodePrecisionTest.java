package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.DIVISION_BY_ZERO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.logical.InvalidMappingPathRule;
import ru.akvine.zond.rules.support.LombokAccessors;

public class ExternalCodePrecisionTest {
    @TempDir
    public Path root;

    public Path source(String name, String content) throws IOException {
        Path path = root.resolve(name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    @Test
    public void exactBytecodeContractsRespectIntOverflowAndIgnoreUnknownEffects() throws IOException {
        Path java = source("MathLib.java", """
                package ext;
                public final class MathLib {
                    static { if (System.nanoTime() != 0) { throw new AssertionError(); } }
                    public static int shard(int value) { return value & 7; }
                    public static int shift(int value) { return value >>> 33; }
                    public static int rem(int value) { return -value % 4; }
                    public static int scale(int value) { return value / 4; }
                    public static int negate(int value) { return -value; }
                    public static int dynamic(int value) { return value % Integer.getInteger("divisor", 6); }
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", root.toString(), java.toString())).isZero();
        Path jar = Files.createTempFile(Files.createDirectories(Path.of("build/tmp/contracts")), "math", ".jar");
        jar.toFile().deleteOnExit();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("ext/MathLib.class"));
            Files.copy(root.resolve("ext/MathLib.class"), out);
            out.closeEntry();
        }
        source("consumer/Client.java", """
                import ext.MathLib;
                public class Client {
                    public int shard() { return 1 / MathLib.shard(8); }
                    public int shift() { return 1 / MathLib.shift(1); }
                    public int rem() { return 1 / MathLib.rem(8); }
                    public int scale() { return 1 / MathLib.scale(3); }
                    public int overflow() { return 1 / (MathLib.negate(-2147483648) + -2147483648); }
                    public int normal() { return 1 / MathLib.shard(5); }
                    public int unknown() { return 1 / MathLib.dynamic(6); }
                }
                """);
        LoadResult loaded = new FileSystemSourceLoader().load(root.resolve("consumer"), path -> true, List.of(jar), 1);
        assertThat(loaded.failedLibraries()).isEmpty();
        assertThat(FlowAnalysis.of(loaded.sources()).findings(Set.of(DIVISION_BY_ZERO)))
                .extracting(issue -> issue.finding().node().getBegin().orElseThrow().line)
                .containsExactlyInAnyOrder(3, 4, 5, 6, 7);
    }

    @Test
    public void generatedMapperParticipatesInCallGraphOnceEvenWithTwoBuildSystems() throws IOException {
        source("src/main/java/demo/Read.java", """
                package demo;
                @Mapper interface Read { int lookup(int id); }
                class Use {
                    public void run(Read mapper, int[] ids) {
                        for (int id : ids) {
                            mapper.lookup(id);
                        }
                    }
                }
                interface OrderRepository { int findById(int id); }
                """);
        String mapper = """
                package demo;
                @Generated("org.mapstruct.ap.MappingProcessor")
                public class ReadImpl implements Read {
                    private OrderRepository repository;
                    public int lookup(int id) { return repository.findById(id); }
                }
                """;
        source("target/generated-sources/annotations/demo/ReadImpl.java", mapper);
        source("build/generated/sources/annotationProcessor/java/main/demo/ReadImpl.java", mapper);
        LoadResult loaded = new FileSystemSourceLoader().load(root, path -> true, List.of(), 2);
        assertThat(loaded.copies()).hasSize(1);
        assertThat(ExecutionAccuracyTest.scanner().scan(root).violations()).singleElement()
                .satisfies(issue -> {
                    assertThat(issue.line()).isEqualTo(6);
                    assertThat(issue.message()).contains("repository.findById");
                });
    }

    @Test
    public void delombokGettersUseActualFieldNamesAndAreInvalidatedOnRebuild() throws IOException {
        source("src/main/java/demo/Input.java", "package demo; public class Input { private String mLabel; }");
        source("src/main/java/demo/Convert.java", """
                package demo;
                class Output { public String name; }
                @Mapper interface Convert {
                    @Mapping(source="label", target="name")
                    Output convert(Input value);
                }
                """);
        String expanded = """
                package demo;
                public class Input {
                    private String mLabel;
                    public String getLabel() { return this.mLabel; }
                }
                """;
        Path generated = source("build/generated/sources/delombok/demo/Input.java", expanded);
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        assertThat(mappingErrors(loader, true)).isEmpty();
        Files.writeString(generated, expanded.replace("getLabel", "getOther"));
        assertThat(mappingErrors(loader, false)).hasSize(1);
    }

    public List<Violation> mappingErrors(FileSystemSourceLoader loader, boolean expectedGetter) {
        LoadResult loaded = loader.load(root, path -> true, List.of(), 2);
        assertThat(loaded.sources()).hasSize(2);
        assertThat(loaded.copies()).hasSize(1);
        assertThat(loaded.sources().stream().flatMap(source -> source.unit().getClassByName("Input").stream())
                .anyMatch(type -> LombokAccessors.of(type).getter("getLabel").isPresent())).isEqualTo(expectedGetter);
        return new InvalidMappingPathRule().checkContext(new ScanContext(root, loaded.sources(), List.of(), List.of()));
    }
}
