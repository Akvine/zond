package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.SyntheticConstructorAccessRule;
import ru.akvine.zond.rules.files.JavaVersions;
import ru.akvine.zond.rules.logical.DefaultCharsetRule;
import ru.akvine.zond.rules.logical.DockerJavaOlderThanBuildRule;

import javax.tools.ToolProvider;
import java.io.DataInputStream;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaReleasePrecisionTest {
    private static final String CODE = """
            public class Box {
                public static class Part { private Part() {} }
                public Part make() { return new Part(); }
                public String decode(byte[] input) { return new String(input); }
            }
            """;

    @ParameterizedTest
    @ValueSource(ints = {8, 11, 17, 18, 21})
    public void checksClassFileAndActualAccessBridges(int level, @TempDir Path root) throws Exception {
        Path file = Files.writeString(root.resolve("Box.java"), CODE);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-Xlint:-options",
                "--release", Integer.toString(level), "-d", root.toString(), file.toString())).isZero();
        int measured;
        try (DataInputStream bytes = new DataInputStream(Files.newInputStream(root.resolve("Box.class")))) {
            assertThat(bytes.readInt()).isEqualTo(0xCAFEBABE);
            bytes.readUnsignedShort();
            measured = bytes.readUnsignedShort() - 44;
        }
        boolean synthetic;
        try (URLClassLoader loader = new URLClassLoader(new URL[]{root.toUri().toURL()}, null)) {
            Class<?> type = loader.loadClass("Box$Part");
            synthetic = Arrays.stream(type.getDeclaredConstructors()).anyMatch(Constructor::isSynthetic);
        }
        for (TextFile build : List.of(
                build(root, "build.gradle", """
                        java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
                        def level = %d
                        tasks.named('compileJava') { options.release.set(level) }
                        tasks.named('compileTestJava') { options.release.set(8) }
                        """.formatted(level)),
                build(root, "pom.xml", """
                        <project><properties>
                            <java.version>21</java.version>
                            <jvm>%d</jvm><compiler>${jvm}</compiler>
                            <maven.compiler.release>${compiler}</maven.compiler.release>
                        </properties></project>
                        """.formatted(level)))) {
            TextFile docker = new TextFile(root.resolve("Dockerfile"), List.of("FROM eclipse-temurin:17"),
                    TextFileType.DOCKERFILE);
            ScanContext context = new ScanContext(root, List.of(source("Box.java")), List.of(), List.of(build, docker));
            assertThat(JavaVersions.of(context).build(build).runtime()).isEqualTo(measured);
            assertThat(new SyntheticConstructorAccessRule().checkContext(context)).hasSize(synthetic ? 1 : 0);
            assertThat(new DefaultCharsetRule().checkContext(context)).hasSize(measured < 18 ? 1 : 0);
            assertThat(new DockerJavaOlderThanBuildRule().checkContext(context)).hasSize(measured > 17 ? 1 : 0);
        }
    }

    @Test
    public void separatesCompilerMainFromTestsAndUnrelatedPlugins(@TempDir Path root) {
        TextFile pom = build(root, "pom.xml", """
                <project>
                    <properties><maven.compiler.release>8</maven.compiler.release></properties>
                    <build><plugins>
                        <plugin><artifactId>maven-compiler-plugin</artifactId>
                            <configuration><release>11</release></configuration>
                            <executions>
                                <execution><id>default-compile</id>
                                    <configuration><release>21</release></configuration>
                                </execution>
                                <execution><id>default-testCompile</id>
                                    <configuration><release>8</release></configuration>
                                </execution>
                            </executions>
                        </plugin>
                        <plugin><artifactId>maven-jar-plugin</artifactId>
                            <configuration><release>8</release></configuration>
                        </plugin>
                    </plugins></build>
                    <profiles><profile><id>other</id>
                        <properties><maven.compiler.release>11</maven.compiler.release></properties>
                    </profile></profiles>
                </project>
                """);
        assertThat(new JavaVersions(List.of(pom)).build(pom).explicitTarget()).isEqualTo(21);
    }

    @Test
    public void sharesVerifiedParentAcrossProjectParts(@TempDir Path root) {
        TextFile parent = build(root, "pom.xml", """
                <project><groupId>app</groupId><artifactId>base</artifactId><version>1</version>
                    <build><pluginManagement><plugins>
                        <plugin><artifactId>maven-compiler-plugin</artifactId>
                            <configuration><release>${java.level}</release></configuration>
                        </plugin>
                    </plugins></pluginManagement></build>
                </project>
                """);
        String child = """
                <project><parent><groupId>app</groupId><artifactId>base</artifactId><version>1</version></parent>
                    <artifactId>client</artifactId>
                    <properties><java.level>17</java.level></properties>
                </project>
                """;
        TextFile file = build(root, "client/pom.xml", child);
        TextFile wrong = build(root, "other/pom.xml", child.replace("base", "unrelated"));
        List<TextFile> files = List.of(file, wrong);
        ScanContext context = new ScanContext(root, List.of(), List.of(), files, List.of(parent, file, wrong));
        JavaVersions versions = JavaVersions.of(context);
        assertThat(versions.build(file).runtime()).isEqualTo(17);
        assertThat(versions.build(wrong).runtime()).isZero();
        assertThat(JavaVersions.of(context)).isSameAs(versions);
    }

    @Test
    public void doesNotBorrowTheVersionOfAnotherModule(@TempDir Path root) {
        SourceFile current = source("service/src/Box.java");
        SourceFile legacy = source("compat/src/Box.java");
        SourceFile unknown = source("external/src/Box.java");
        ScanContext context = new ScanContext(root, List.of(current, legacy, unknown), List.of(), List.of(
                build(root, "build.gradle", "targetCompatibility = 8"),
                build(root, "external/build.gradle", "options.release.set(findVersion())"),
                build(root, "service/build.gradle.kts", """
                        // options.release.set(8)
                        val comment = "targetCompatibility = 8"
                        tasks.named<JavaCompile>("compileJava") {
                            options.release.set(11)
                            options.release.set(
                                21
                            )
                        }
                        tasks.named<JavaCompile>("compileTestJava") {
                            options.release.set(8)
                        }
                        """)));
        assertThat(new DefaultCharsetRule().checkContext(context)).extracting(Violation::file)
                .containsExactly(legacy.path(), unknown.path());
        assertThat(new SyntheticConstructorAccessRule().checkContext(context)).extracting(Violation::file)
                .containsExactly(legacy.path());
    }

    @Test
    public void unresolvedReleaseOverridesKnownTargetAndDisagreeingBuildsCancel(@TempDir Path root) {
        TextFile pom = build(root, "pom.xml", """
                <project><properties><maven.compiler.target>8</maven.compiler.target>
                <maven.compiler.release>${missing}</maven.compiler.release></properties></project>
                """);
        TextFile old = build(root, "build.gradle", "targetCompatibility = '1.8'");
        TextFile recent = build(root, "build.gradle.kts", "options.release.set(17)");
        assertThat(new JavaVersions(List.of(pom)).build(pom).runtime()).isZero();
        assertThat(new JavaVersions(List.of(old, recent)).forSource(root.resolve("src/Box.java")).runtime()).isZero();
    }

    private SourceFile source(String file) {
        return RuleTests.parse(Path.of(file), CODE);
    }

    private TextFile build(Path root, String file, String source) {
        TextFileType type = file.endsWith("pom.xml") ? TextFileType.POM : TextFileType.GRADLE;
        return new TextFile(root.resolve(file), source.lines().toList(), type);
    }
}
