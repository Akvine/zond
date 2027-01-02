package ru.akvine.zond.loaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.TextFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class ResourceFilesTest {
    @Test
    public void skipsExcludedTreesBeforeTestingFilesAndPreservesSortOrder(@TempDir Path temp) throws IOException {
        Path root = Files.createDirectory(temp.resolve("build"));
        Path last = write(root, "z/file.sql");
        Path first = write(root, "a/file.sql");
        write(root, "a/build/sub/file.sql");
        write(root, "node_modules/db/file.sql");
        List<Path> visited = new ArrayList<>();

        List<Path> files = ResourceFiles.list(root, Set.of("build", "node_modules"), visited::add);

        assertThat(visited).containsExactlyInAnyOrder(first, last);
        assertThat(files).containsExactly(first, last);
        assertThat(new FileSystemTextFileLoader().load(root, path -> !path.equals(first)))
                .extracting(TextFile::path).containsExactly(last);
    }

    @Test
    public void unreadableConfigDoesNotHideLaterModulesOrCustomProperties(@TempDir Path root) throws IOException {
        Path broken = write(root, "a/application.properties");
        Files.write(broken, new byte[]{(byte) 0xC3, 0x28});
        Path normal = write(root, "b/application.properties");
        Path custom = write(root, "c/service-prod.properties");
        write(root, "d/application.properties");
        write(root, "target/service-prod.properties");

        List<ConfigFile> loaded = new FileSystemConfigLoader().load(root,
                file -> !file.startsWith(root.resolve("d")), Set.of("service"));

        assertThat(loaded).extracting(ConfigFile::path).containsExactly(normal, custom);
    }

    @Test
    public void onlyRecognizablePropertiesCanFallBackToLatin1(@TempDir Path root) throws IOException {
        String data = "clé=café";
        Path primary = Files.writeString(root.resolve("application.properties"), data);
        Path legacy = Files.writeString(root.resolve("application-fr.properties"), data,
                java.nio.charset.StandardCharsets.ISO_8859_1);
        Path yaml = Files.writeString(root.resolve("application.yml"), "clé: café",
                java.nio.charset.StandardCharsets.ISO_8859_1);
        Path binary = Files.writeString(root.resolve("application-bin.properties"), data + (char) 0,
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(ResourceLines.read(primary)).containsExactly(data);
        assertThat(ResourceLines.read(legacy)).containsExactly(data);
        assertThat(new FileSystemConfigLoader().read(legacy).properties()).singleElement()
                .satisfies(property -> assertThat(property.value()).isEqualTo("café"));
        for (Path invalid : List.of(yaml, binary)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ResourceLines.read(invalid))
                    .isInstanceOf(java.nio.charset.CharacterCodingException.class);
        }
    }

    @Test
    public void acceptsDirectFilesAndIgnoresMissingInputs(@TempDir Path root) throws IOException {
        Path sql = write(root, "target/schema.sql");
        Path properties = write(root, "out/application.properties");
        Path missing = root.resolve("missing");
        FileSystemTextFileLoader textLoader = new FileSystemTextFileLoader();
        FileSystemConfigLoader configLoader = new FileSystemConfigLoader();
        assertThat(textLoader.load(sql, path -> true)).extracting(TextFile::path).containsExactly(sql);
        assertThat(configLoader.load(properties)).extracting(ConfigFile::path).containsExactly(properties);
        assertThat(configLoader.load(missing)).isEmpty();
        assertThat(textLoader.load(missing, path -> true)).isEmpty();
    }

    public static Path write(Path root, String relative) throws IOException {
        Path path = root.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "key=value");
    }
}
