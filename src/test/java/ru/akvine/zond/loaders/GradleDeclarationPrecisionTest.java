package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.BuildFiles.Dependency;
import ru.akvine.zond.rules.files.BuildFiles.Variant;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class GradleDeclarationPrecisionTest {
    private List<Dependency> dependencies(String source) {
        TextFile file = new TextFile(Path.of("build.gradle"), source.lines().toList(), TextFileType.GRADLE);
        return BuildFiles.dependencies(file, List.of(file));
    }

    private GradleBuildFiles.Declared classpath(String source) {
        Map<String, String> variables = new HashMap<>();
        GradleBuildFiles.readVariables(source, variables);
        return GradleBuildFiles.read(source, variables, Map.of());
    }

    @Test
    public void preservesLocationsConfigurationsAndPlatformsOnSameLine() {
        String source = """
                plugins { id("java") }
                dependencies { implementation 'g:core:1'; api platform("g:bom:1"); testImplementation("g:test:2") }
                dependencies.add("implementation", "g:adapter:3:thin@zip") // implementation 'ignored:comment'
                """;
        assertThat(dependencies(source)).containsExactly(
                new Dependency("g", "core", "1", "implementation", 2, false),
                new Dependency("g", "bom", "1", "api", 2, true),
                new Dependency("g", "test", "2", "testImplementation", 2, false),
                new Dependency("g", "adapter", "3", "implementation", 3, false, new Variant("zip", "thin", "")));
        assertThat(classpath(source).dependencies()).containsExactly(
                new GradleBuildFiles.Coordinate("g", "core", "1"),
                new GradleBuildFiles.Coordinate("g", "adapter", "3", "thin", "zip"));
        assertThat(classpath(source).platforms()).containsExactly(new GradleBuildFiles.Coordinate("g", "bom", "1"));
    }

    @Test
    public void resolvesMultilineCoordinatesNamedArgumentsAndVariables() {
        String source = """
                val release = "2.3"
                dependencies {
                    implementation(
                        "g:core:$release"
                    )
                    api /* a */ group: 'g', name: 'adapter',
                        version: release, classifier: 'all', ext: 'aar'
                    add("testImplementation", "g:suite:${release}")
                }
                """;
        assertThat(dependencies(source)).containsExactly(
                new Dependency("g", "core", "2.3", "implementation", 3, false),
                new Dependency("g", "adapter", "2.3", "api", 6, false, new Variant("aar", "all", "")),
                new Dependency("g", "suite", "2.3", "testImplementation", 8, false));
        assertThat(classpath(source).dependencies()).containsExactly(
                new GradleBuildFiles.Coordinate("g", "core", "2.3"),
                new GradleBuildFiles.Coordinate("g", "adapter", "2.3", "all", "aar"));
    }

    @Test
    public void ignoresCommentsAndSampleScriptsAndSeparatesConstraints() {
        String source = """
                /* comment
                implementation 'g:comment:0'
                */
                val sample = "example { implementation 'g:text:0' }"
                def template = '''
                    implementation 'g:docs:0'
                '''
                dependencies { constraints { implementation 'g:managed:1' }; api("g:real") }
                """;
        assertThat(dependencies(source)).containsExactly(
                new Dependency("g", "managed", "1", "implementation", 8, true),
                new Dependency("g", "real", "", "api", 8, false));
        assertThat(classpath(source).dependencies()).containsExactly(new GradleBuildFiles.Coordinate("g", "real", ""));
    }
}
