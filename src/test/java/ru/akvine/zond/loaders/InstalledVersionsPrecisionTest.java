package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ModuleClasspath;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class InstalledVersionsPrecisionTest {
    @TempDir
    public Path folder;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[1,2) | 1.0.Final | true",
            "[1,2) | 1.0-SNAPSHOT | false",
            "[1,2) | 1.0-sp1 | true",
            "[1,2) | 2.0-RC1 | true",
            "[1,2) | 2.0-ga | false",
            "[1.0] | 1.0.0 | true",
            "(,1.0],[2.0,) | 1.0-RC1 | true",
            "(,1.0],[2.0,) | 1.0-sp2 | false",
            "(,1.0],[2.0,) | 2.0.Final | true",
            "[1.0-alpha,1.0) | 1.0-beta | true",
            "[1.0-alpha,1.0) | 1.0 | false",
            "[1.0-rc1,1.0-rc10) | 1.0-rc2 | true",
            "(1.0-rc1,1.0-rc10) | 1.0-rc1 | false",
            "1.+ | 1.99 | true",
            "1.+ | 11.99 | false",
            "+ | 4.3 | true"
    })
    public void recognizesMavenRangesButPreservesTheGradlePrefix(String request, String version, boolean expected) {
        assertThat(InstalledVersions.selection(request).flatMap(filter -> filter.match(version)).isPresent())
                .isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1.0,2.0", "1.0", "1.foo", "(1,2,3]", "[${min},3)"})
    public void neverWidensUnusableRangesOrExactVersionsToAllInstalledVersions(String request) {
        assertThat(InstalledVersions.latest(request, List.of("1", "3"), value -> true)).isEmpty();
    }

    @Test
    public void comparisonSurvivesLargeNumericPartsAndDeterministicallySelectsEquivalentReleases() {
        List<String> installed = new ArrayList<>(List.of("1", "1.0", "1.0.0", "1.0.Final", "1.0-SNAPSHOT",
                "1.9999999999", "1.10000000000", "1.10000000001"));
        for (int pass = 0; pass < 2; pass++) {
            assertThat(InstalledVersions.latest("[1.0]", installed, value -> true)).contains("1.0");
            assertThat(InstalledVersions.latest("[1.0,1.0]", installed, value -> true)).contains("1");
            assertThat(InstalledVersions.latest("[1,2)", installed, value -> !value.endsWith("00001")))
                    .contains("1.10000000000");
            Collections.reverse(installed);
        }
    }

    @Test
    public void localVersionFromAQualifiedRangeRemainsAnEstimateInsteadOfProvingAContract() throws IOException {
        Path repo = Files.createDirectories(folder.resolve("repo"));
        Path project = Files.createDirectories(folder.resolve("project"));
        Files.writeString(project.resolve("pom.xml"), """
                <project>
                  <groupId>demo</groupId><artifactId>app</artifactId><version>1</version>
                  <dependencies>
                    <dependency><groupId>demo</groupId><artifactId>lib</artifactId><version>[1.0-rc1,1.0)</version></dependency>
                  </dependencies>
                </project>
                """);
        for (String version : List.of("1.0-rc2", "1.0-rc10", "1.0", "1.0-sp1")) {
            Path directory = Files.createDirectories(repo.resolve("demo/lib").resolve(version));
            Files.createFile(directory.resolve("lib-" + version + ".jar"));
        }

        ModuleClasspath.Scope result = new MavenClasspathResolver(repo, folder.resolve("empty")).resolve(project)
                .modules().forFile(project.resolve("App.java"));
        Path expected = repo.resolve("demo/lib/1.0-rc10/lib-1.0-rc10.jar");
        assertThat(result.jars()).containsExactly(expected);
        assertThat(result.estimated()).containsExactly(expected);
    }
}
