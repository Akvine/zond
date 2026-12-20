package ru.akvine.zond.loaders;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

public class BootArtifactsTest {
    private static final String LIBRARY = "BOOT-INF/lib/sdk-1.0.jar";
    private static final String METADATA = "META-INF/maven/com.example/sdk/pom.properties";
    private static final String PROPERTIES = "groupId=com.example\nartifactId=sdk\nversion=1.0\n";

    @Test
    public void verifiesAndReusesOneCopyUntilClose(@TempDir Path root) throws IOException {
        byte[] library = library("one");
        Path app = application(root.resolve("target"), Map.of(LIBRARY, library));
        // Spring Boot может добавить текст запуска перед первым заголовком ZIP.
        ByteArrayOutputStream prefixed = new ByteArrayOutputStream();
        prefixed.writeBytes(bytes("#!/bin/sh\n"));
        prefixed.writeBytes(Files.readAllBytes(app));
        Files.write(app, prefixed.toByteArray());
        Path path;
        try (BootArtifacts artifacts = new BootArtifacts()) {
            artifacts.index(List.of(root, root));
            assertThat(artifacts.find("other.group", "sdk", "1.0")).isEmpty();
            assertThat(artifacts.find("com.example", "sdk", "1.1")).isEmpty();
            assertThat(artifacts.resolvedCount()).isZero();
            path = artifacts.find("com.example", "sdk", "1.0").orElseThrow();
            assertThat(path.getFileName().toString()).isEqualTo("sdk-1.0.jar");
            assertThat(Files.readAllBytes(path)).isEqualTo(library);
            assertThat(path.startsWith(root)).isFalse();
            List<Path> copies = IntStream.range(0, 12).parallel()
                    .mapToObj(index -> artifacts.find("com.example", "sdk", "1.0").orElseThrow())
                    .toList();
            assertThat(copies).containsOnly(path);
            assertThat(artifacts.resolvedCount()).isOne();
            Files.delete(app);
            artifacts.index(List.of(root));
            assertThat(artifacts.resolvedCount()).isZero();
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isEmpty();
            assertThat(path).isRegularFile();
        }
        assertThat(path).doesNotExist();
        assertThat(path.getParent()).doesNotExist();
    }

    @Test
    public void rejectsConflictingDuplicatesRegardlessOfModuleOrder(@TempDir Path root) throws IOException {
        Path first = root.resolve("first");
        Path second = root.resolve("second");
        byte[] shared = library("same");
        application(first.resolve("target"), Map.of(LIBRARY, shared));
        Path app = application(second.resolve("build/libs"), Map.of(LIBRARY, shared));
        try (BootArtifacts artifacts = new BootArtifacts()) {
            artifacts.index(List.of(first, second));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isPresent();
            Files.write(app, archive(Map.of(LIBRARY, library("different"))));
            artifacts.index(List.of(first, second));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isEmpty();
            artifacts.index(List.of(second, first));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isEmpty();
            artifacts.index(List.of(second));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isPresent();
        }
    }

    @Test
    public void filenameAndPartialMetadataAreInsufficient(@TempDir Path root) throws IOException {
        List<byte[]> invalid = List.of(
                bytes("broken"),
                archive(Map.of("META-INF/maven/wrong/sdk/pom.properties", bytes(PROPERTIES))),
                archive(Map.of(METADATA, bytes(PROPERTIES.replace("com.example", "com.other")))),
                archive(Map.of(METADATA, bytes(PROPERTIES.replace("sdk", "different")))),
                archive(Map.of(METADATA, bytes(PROPERTIES.replace("1.0", "2.0")))),
                archive(Map.of(METADATA, bytes("version=2.0\n" + PROPERTIES))),
                archive(Map.of(METADATA, bytes(PROPERTIES + "#" + "x".repeat(17000)))),
                archive(Map.of(METADATA, bytes(PROPERTIES), "../outside", bytes("ignored"))),
                archive(Map.of(METADATA, bytes(PROPERTIES), "drive\\..\\outside", bytes("ignored"))));
        try (BootArtifacts artifacts = new BootArtifacts()) {
            for (byte[] nested : invalid) {
                application(root.resolve("target"), Map.of(LIBRARY, nested));
                artifacts.index(List.of(root));
                assertThat(artifacts.find("com.example", "sdk", "1.0")).isEmpty();
            }
        }
    }

    @Test
    public void doesNotInferSnapshotsOrUseUntrustedPaths(@TempDir Path root) throws IOException {
        String version = "1.0-SNAPSHOT";
        String timestamp = "1.0-20240101.080000-1";
        application(root.resolve("target"), Map.of(
                "BOOT-INF/lib/sdk-" + version + ".jar",
                archive(Map.of(METADATA, bytes(PROPERTIES.replace("1.0", version)))),
                "BOOT-INF/lib/sdk-" + timestamp + ".jar",
                archive(Map.of(METADATA, bytes(PROPERTIES.replace("1.0", timestamp)))),
                "BOOT-INF/lib/../sdk-1.0.jar", library("nested"),
                "lib/sdk-1.0.jar", library("other"),
                "BOOT-INF/lib/sdk-1.0-tests.jar", library("classifier")));
        try (BootArtifacts artifacts = new BootArtifacts()) {
            artifacts.index(List.of(root));
            for (String invalid : List.of(version, timestamp, "1.0", ".", "..", "[1,2)", "1\\.0", "1/0")) {
                assertThat(artifacts.find("com.example", "sdk", invalid)).isEmpty();
            }
            assertThat(artifacts.find("com.example", "../sdk", "1.0")).isEmpty();
            assertThat(artifacts.find("com.example", "sdk", null)).isEmpty();
        }
    }

    @Test
    public void usesOnlyDirectBuildOutputsAndRejectsLateReplacements(@TempDir Path root) throws IOException {
        Path module = Files.createDirectories(root.resolve("module"));
        Path other = application(root.resolve("sibling/target"), Map.of(LIBRARY, library("external")));
        application(module.resolve("target/older"), Map.of(LIBRARY, library("outdated")));
        application(module.resolve("build"), Map.of(LIBRARY, library("wrong directory")));
        try {
            Files.createSymbolicLink(module.resolve("target/link.jar"), other);
            Files.createSymbolicLink(module.resolve("build/libs"), other.getParent());
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            // На Windows создание ссылок может быть недоступно без режима разработчика.
        }
        try (BootArtifacts artifacts = new BootArtifacts()) {
            artifacts.index(List.of(module));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isEmpty();
            Path file = application(module.resolve("target"), Map.of(LIBRARY, library("indexed")));
            artifacts.index(List.of(module));
            Files.write(file, archive(Map.of(LIBRARY, library("unexpected replacement"), "extra", new byte[1])));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isEmpty();
            artifacts.index(List.of(module));
            assertThat(artifacts.find("com.example", "sdk", "1.0")).isPresent();
        }
    }

    @Test
    public void resolverPrefersRepositoryAndReportsMissingParentsAndPlatforms(@TempDir Path root) throws IOException {
        Path pom = root.resolve("pom.xml");
        String base = """
                <project>
                    <groupId>com.example</groupId><artifactId>app</artifactId><version>1</version>
                    <dependencies><dependency>
                        <groupId>com.example</groupId><artifactId>sdk</artifactId><version>1.0</version>
                    </dependency></dependencies>
                </project>
                """;
        Files.writeString(pom, base.replace("<project>", """
                <project>
                    <parent>
                        <groupId>corp</groupId><artifactId>parent</artifactId><version>2</version><relativePath/>
                    </parent>
                    <dependencyManagement><dependencies><dependency>
                        <groupId>corp</groupId><artifactId>bom</artifactId><version>3</version>
                        <type>pom</type><scope>import</scope>
                    </dependency></dependencies></dependencyManagement>
                """));
        application(root.resolve("target"), Map.of(LIBRARY, library("embedded")));
        Path local = root.resolve("repository");
        MavenClasspathResolver resolver = new MavenClasspathResolver(local, root.resolve("gradle"));
        MavenClasspathResolver.Resolved ordinary = resolver.resolve(root);
        assertThat(ordinary.missing()).containsExactly("com.example:sdk:1.0");
        assertThat(ordinary.modules().missingModels()).containsExactly("BOM corp:bom:3", "parent corp:parent:2");
        Path extracted;
        try (BootArtifacts packaged = new BootArtifacts()) {
            MavenClasspathResolver.Resolved result = resolver.resolve(root, packaged);
            assertThat(result.missing()).isEmpty();
            assertThat(result.modules().missingModels()).isEqualTo(ordinary.modules().missingModels());
            assertThat(result.jars()).hasSize(1);
            extracted = result.jars().getFirst();
            assertThat(extracted).isRegularFile();
            assertThat(result.modules().forFile(root.resolve("Example.java")).estimated()).isEmpty();
        }
        assertThat(extracted).doesNotExist();
        Files.writeString(pom, base);
        Path version = Files.createDirectories(local.resolve("com/example/sdk/1.0"));
        Path jar = Files.write(version.resolve("sdk-1.0.jar"), library("installed"));
        try (BootArtifacts packaged = new BootArtifacts()) {
            MavenClasspathResolver.Resolved result = resolver.resolve(root, packaged);
            assertThat(result.jars()).containsExactly(jar);
            assertThat(result.modules().missingModels()).isEmpty();
            assertThat(packaged.resolvedCount()).isZero();
        }
    }

    private Path application(Path folder, Map<String, byte[]> contents) throws IOException {
        return Files.write(Files.createDirectories(folder).resolve("application-SNAPSHOT.jar"), archive(contents));
    }

    private byte[] library(String content) throws IOException {
        return archive(Map.of(METADATA, bytes(PROPERTIES), "demo/Api.class", bytes(content)));
    }

    private byte[] archive(Map<String, byte[]> contents) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> item : contents.entrySet()) {
                zip.putNextEntry(new ZipEntry(item.getKey()));
                zip.write(item.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.ISO_8859_1);
    }
}
