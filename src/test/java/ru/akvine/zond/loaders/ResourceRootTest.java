package ru.akvine.zond.loaders;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ru.akvine.zond.models.LoadResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

class ResourceRootTest {
    @Test
    public void copiesDoNotMakeProjectDeclarationsAmbiguous(@TempDir Path temp) throws IOException {
        Path root=temp.resolve("build/example");
        Path original=Path.of("src/main/java/sample/Thing.java");
        for (String dir : new String[]{"mod","mod/build/spotless-clean/spotlessJava","mod/target/generated","other/build/tool","mod/out/variant"}) {
            Path file=root.resolve(dir).resolve(original);
            Files.createDirectories(file.getParent());
            Files.writeString(file,dir.endsWith("generated") ? "package generated; class Thing {}"
                    : dir.endsWith("variant") ? "package sample; class Thing { void variant() {} }"
                    : "package sample; class Thing { void hello() {} }");
        }
        FileSystemSourceLoader loader=new FileSystemSourceLoader();
        LoadResult result=loader.load(root,p -> true,java.util.List.of(),2);
        assertThat(result.failedFiles()).isEmpty();
        assertThat(result.copies()).containsExactly(root.resolve("mod/build/spotless-clean/spotlessJava").resolve(original));
        assertThat(result.sources()).hasSize(4);
        LoadResult filtered=loader.load(root,p -> !p.equals(root.resolve("mod").resolve(original)),java.util.List.of(),1);
        assertThat(filtered.copies()).isEmpty();
        assertThat(filtered.sources()).hasSize(4);
    }

    @Test
    public void buildDirectoriesAreRelativeToTheScanRoot(@TempDir Path temp) throws IOException {
        Path root=temp.resolve("build/workspace/service");
        Path resources=root.resolve("src/main/resources");
        Path copy=root.resolve("build/resources/main");
        for (Path dir : new Path[]{resources,copy}) {
            Files.createDirectories(dir.resolve("db/migration"));
            Files.writeString(dir.resolve("application.properties"),"spring.application.name=store");
            Files.writeString(dir.resolve("db/migration/V1__init.sql"),"create table items(id int);");
        }
        assertThat(new FileSystemConfigLoader().load(root)).extracting(file -> file.path())
                .containsExactly(resources.resolve("application.properties"));
        assertThat(new FileSystemTextFileLoader().load(root, p -> true)).extracting(file -> file.path())
                .containsExactly(resources.resolve("db/migration/V1__init.sql"));
    }
}
