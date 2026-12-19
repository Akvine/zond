package ru.akvine.zond.loaders;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class LibraryContractsPrecisionTest {
    private Path library;

    public Path source(Path directory, String name, String content) throws IOException {
        Path path = directory.resolve(name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    @BeforeAll
    public void compile(@TempDir Path directory) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-d", directory.toString()));
        for (String annotation : List.of("NullMarked", "NullUnmarked", "NullnessUnspecified", "Nullable")) {
            options.add(source(directory, annotation + ".java", """
                    package org.jspecify.annotations;
                    import java.lang.annotation.*;
                    @Target({ElementType.TYPE_USE, ElementType.METHOD, ElementType.PACKAGE, ElementType.TYPE})
                    public @interface %s {}
                    """.formatted(annotation)).toString());
        }
        options.add(source(directory, "Contract.java", """
                package org.jetbrains.annotations;
                public @interface Contract { String value() default ""; boolean pure() default false; }
                """).toString());
        options.add(source(directory, "package-info.java", """
                @org.jspecify.annotations.NullMarked package ext;
                """).toString());
        options.add(source(directory, "Api.java", """
                package ext;
                import org.jspecify.annotations.*;
                import org.jetbrains.annotations.Contract;
                public class Api {
                    public static String value(String required, @Nullable String optional) { return required; }
                    @NullUnmarked public static String free(String value) { return value; }
                    public static @Nullable String empty() { return null; }
                    public static @NullnessUnspecified String uncertain(@NullnessUnspecified String a) { return a; }
                    public static <T> T generic(T arg) { return arg; }
                    @NullUnmarked @Contract("_, null -> fail")
                    public static void check(String a, String b) {}
                    @NullUnmarked @Contract("null, null -> fail")
                    public static void pair(String a, String b) {}
                    public static String update(int[] data) { data[0] = 2; return "ok"; }
                    @Contract(pure = true) public static String read(int[] data) { return "" + data[0]; }
                    public static class Nested { @Deprecated public static String old() { return "old"; } }
                }
                """).toString());
        options.add(source(directory, "More.java", """
                package ext;
                import org.jspecify.annotations.*;
                @NullUnmarked public class More {
                    public static String value(String arg) { return arg; }
                    @NullMarked public static String needed(String arg) { return arg; }
                }
                """).toString());
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new))).isZero();
        library = directory.resolve("contracts.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(library));
             Stream<Path> classes = Files.walk(directory)) {
            for (Path file : classes.filter(path -> path.toString().endsWith(".class")).toList()) {
                out.putNextEntry(new JarEntry(directory.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
    }

    public SourceFile use(Path directory, String expression) throws IOException {
        source(directory, "Caller.java", "import ext.Api; import ext.More; class Caller { void run() { "
                + expression + "; } }");
        return new FileSystemSourceLoader().load(directory, path -> true, List.of(library)).sources().getFirst();
    }

    public BytecodeContracts.Annotations metadata(Path directory, String expression) throws IOException {
        SourceFile source = use(directory, expression);
        return source.unit().getData(BytecodeContracts.KEY).annotations(source.nodesOf(MethodCallExpr.class).getFirst());
    }

    @Test
    public void packageDefaultsRespectNullableParameters(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.value(null, null)");
        assertThat(contract.required()).isTrue();
        assertThat(contract.nonNull()).containsExactly(0);
        SourceFile source = use(directory, "Api.value(null, null)");
        assertThat(FlowAnalysis.of(List.of(source)).findings(Set.of(FlowAnalysis.Kind.NULL_ARGUMENT))).hasSize(1);
    }

    @Test
    public void methodCanCancelPackageDefault(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.free(null)");
        assertThat(contract.required()).isFalse();
        assertThat(contract.nonNull()).isEmpty();
    }

    @Test
    public void classCanCancelAndMethodRestoreDefault(@TempDir Path directory) throws IOException {
        assertThat(metadata(directory, "More.value(null)").nonNull()).isEmpty();
        assertThat(metadata(directory, "More.needed(null)").nonNull()).containsExactly(0);
    }

    @Test
    public void unspecifiedUsageAndTypeVariablesRemainUnknown(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.uncertain(null)");
        assertThat(contract.required()).isFalse();
        assertThat(contract.nonNull()).isEmpty();
        assertThat(metadata(directory, "Api.generic(null)").required()).isFalse();
    }

    @Test
    public void nullableReturnOverridesPackageDefault(@TempDir Path directory) throws IOException {
        BytecodeContracts.Annotations contract = metadata(directory, "Api.empty()");
        assertThat(contract.nullable()).isTrue();
        assertThat(contract.required()).isFalse();
    }

    @Test
    public void onlyIndependentNullFailuresImplyRequiredParameters(@TempDir Path directory) throws IOException {
        assertThat(metadata(directory, "Api.check(null, null)").nonNull()).containsExactly(1);
        assertThat(metadata(directory, "Api.pair(null, null)").nonNull()).isEmpty();
    }

    @Test
    public void nonNullResultsDoNotProveArgumentsRemainUnchanged(@TempDir Path directory) throws IOException {
        SourceFile source = use(directory, """
                int[] mutable = new int[] {0};
                Api.update(mutable);
                int changed = 1 / mutable[0];
                int[] stable = new int[] {0};
                Api.read(stable);
                int unchanged = 1 / stable[0]
                """.stripTrailing());
        assertThat(FlowAnalysis.of(List.of(source)).findings(Set.of(FlowAnalysis.Kind.DIVISION_BY_ZERO)))
                .extracting(issue -> issue.finding().node().getBegin().orElseThrow().line)
                .containsExactly(6);
    }

    @Test
    public void nestedClassUsesBinaryNameForMetadata(@TempDir Path directory) throws IOException {
        assertThat(metadata(directory, "Api.Nested.old()").deprecated()).isTrue();
    }
}
