package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class BuildDescriptorsTest {
    @TempDir
    public Path temporary;

    public static Path create(Path directory, String file) throws IOException {
        Path path = directory.resolve(file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "");
    }

    @Test
    public void preservesOrderingAndExcludesBuildOutputsBeforeCollectingDescriptors() throws IOException {
        Path root = temporary.resolve("target/fixture");
        Path rootBuild = create(root, "build.gradle.kts");
        Path settings = create(root, "settings.gradle");
        Path module = create(root, "api/build.gradle");
        Path pom = create(root, "service/pom.xml");
        Path other = create(root, "adapter/pom.xml");
        create(root, "docs/pom.xml.txt");
        create(root, "config.gradle.kts");
        for (String skipped : new String[]{"build", "target", "out", ".git", ".gradle", ".idea", "node_modules"}) {
            create(root, "api/" + skipped + "/copy/pom.xml");
            create(root, "api/" + skipped + "/copy/build.gradle");
            create(root, skipped + "/nested/settings.gradle.kts");
        }
        BuildDescriptors files = BuildDescriptors.find(root);
        assertThat(files.poms()).containsExactly(other, pom);
        assertThat(files.gradle()).containsExactly(module, rootBuild, settings);
        assertThat(files.directory()).isEqualTo(root);
    }

    @Test
    public void resolvesFileRootsAndKeepsMavenModulesNamedBuildSrc() throws IOException {
        Path root = temporary.resolve("app");
        Path file = create(root, "Entry.java");
        Path module = create(root, "buildSrc/pom.xml");
        create(root, "buildSrc/build.gradle.kts");
        create(root, "api/buildSrc/settings.gradle");
        Path gradle = create(root, "api/buildSrcMain/build.gradle");
        BuildDescriptors descriptors = BuildDescriptors.find(file);
        assertThat(descriptors.directory()).isEqualTo(root);
        assertThat(descriptors.gradle()).containsExactly(gradle);
        assertThat(descriptors.poms()).containsExactly(module);
        assertThat(BuildDescriptors.find(root.resolve("buildSrc")).gradle())
                .containsExactly(root.resolve("buildSrc/build.gradle.kts"));
    }

    @Test
    public void snapshotsAreImmutableAndNotReusedAcrossScans() throws IOException {
        Path root = temporary.resolve("app");
        Path pom = create(root, "backend/pom.xml");
        BuildDescriptors before = BuildDescriptors.find(root);
        Path extra = create(root, "frontend/pom.xml");
        Path script = create(root, "lib/build.gradle.kts");
        BuildDescriptors after = BuildDescriptors.find(root);
        assertThat(before.poms()).containsExactly(pom);
        assertThat(before.gradle()).isEmpty();
        assertThat(after.poms()).containsExactly(pom, extra);
        assertThat(after.gradle()).containsExactly(script);
        assertThatThrownBy(() -> before.poms().add(extra))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
