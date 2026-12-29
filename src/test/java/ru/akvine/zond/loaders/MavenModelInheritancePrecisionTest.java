package ru.akvine.zond.loaders;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ModuleClasspath;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class MavenModelInheritancePrecisionTest {
    @TempDir
    public Path folder;

    public Path project;
    public Path repo;
    public MavenClasspathResolver resolver;

    @BeforeEach
    public void setup() throws IOException {
        project = Files.createDirectories(folder.resolve("project"));
        repo = Files.createDirectories(folder.resolve("repo"));
        resolver = new MavenClasspathResolver(repo, folder.resolve("empty"));
    }

    public String pom(String name, String version, String parent, String contents) {
        return """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  %s
                  <groupId>demo</groupId><artifactId>%s</artifactId><version>%s</version>
                  %s
                </project>
                """.formatted(parent, name, version, contents);
    }

    public String parent(String name, String relative) {
        return """
                <parent>
                  <groupId>demo</groupId><artifactId>%s</artifactId><version>1</version>
                  <relativePath>%s</relativePath>
                </parent>
                """.formatted(name, relative);
    }

    public String dependency(String name, String version, String extra) {
        String tag = version.isEmpty() ? "" : "<version>" + version + "</version>";
        return "<dependency><groupId>demo</groupId><artifactId>" + name + "</artifactId>"
                + tag + extra + "</dependency>";
    }

    public String dependencies(String declarations) {
        return "<dependencies>" + declarations + "</dependencies>";
    }

    public String managed(String declarations) {
        return "<dependencyManagement>" + dependencies(declarations) + "</dependencyManagement>";
    }

    public String bom(String name, String version) {
        return dependency(name, version, "<type>pom</type><scope>import</scope>");
    }

    public Path install(String name, String version, String contents) throws IOException {
        Path directory = Files.createDirectories(repo.resolve("demo").resolve(name).resolve(version));
        String file = name + "-" + version;
        Files.writeString(directory.resolve(file + ".pom"), pom(name, version, "", contents));
        return Files.createFile(directory.resolve(file + ".jar"));
    }

    public Path module(String name, String version, String parent, String contents) throws IOException {
        Path path = Files.createDirectories(project.resolve(name));
        Files.writeString(path.resolve("pom.xml"), pom(name, version, parent, contents));
        return path;
    }

    public Path client(String name, String version, String api, String catalog) throws IOException {
        String settings = """
                <properties>
                  <api.version>%s</api.version>
                  <platform.version>%s</platform.version>
                  <isolated.version>7</isolated.version>
                </properties>
                """.formatted(api, catalog);
        return module(name, version, parent("base", "../pom.xml"), settings
                + dependencies(dependency("library", "", "") + dependency("isolated", "", "")
                + dependency("managed", "", "")));
    }

    @Test
    public void inheritedExpressionsUseEachConsumersPropertiesAndNeverRebindAnImportedBom() throws IOException {
        Files.writeString(project.resolve("pom.xml"), pom("base", "1", "", """
                <packaging>pom</packaging>
                <properties>
                  <api.version>1</api.version>
                  <local.version>${api.version}</local.version>
                  <platform.version>5</platform.version>
                </properties>
                """ + managed(dependency("library", "${local.version}", "") + bom("catalog", "${platform.version}"))
                + dependencies(dependency("inherited", "${api.version}", "") + dependency("match", "${project.version}", ""))));
        Path alpha = client("alpha", "2", "2", "6");
        Path beta = client("beta", "3", "4", "5");
        String catalog = "<packaging>pom</packaging><properties><isolated.version>8</isolated.version></properties>";
        String isolated = dependency("isolated", "${isolated.version}", "");
        install("catalog", "5", catalog + managed(isolated + dependency("managed", "5", "")));
        install("catalog", "6", catalog + managed(isolated + dependency("managed", "6", "")));
        Path common = install("isolated", "8", "");
        install("isolated", "7", "");
        install("inherited", "1", "");
        install("match", "1", "");
        Path alphaApi = install("inherited", "2", "");
        Path alphaLibrary = install("library", "2", "");
        Path alphaMatch = install("match", "2", "");
        Path alphaManaged = install("managed", "6", "");
        Path betaApi = install("inherited", "4", "");
        Path betaLibrary = install("library", "4", "");
        Path betaMatch = install("match", "3", "");
        Path betaManaged = install("managed", "5", "");

        MavenClasspathResolver.Resolved result = resolver.resolve(project);

        assertThat(result.missing()).isEmpty();
        assertThat(result.modules().missingModels()).isEmpty();
        assertThat(result.modules().forFile(alpha.resolve("App.java")).jars())
                .containsExactlyInAnyOrder(alphaApi, alphaLibrary, alphaMatch, alphaManaged, common);
        assertThat(result.modules().forFile(beta.resolve("App.java")).jars())
                .containsExactlyInAnyOrder(betaApi, betaLibrary, betaMatch, betaManaged, common);
    }

    @Test
    public void inheritedExplicitManagementPrecedesAnImportedBomAndCarriesScopeAndExclusions() throws IOException {
        String blocked = """
                <exclusions>
                  <exclusion><groupId>demo</groupId><artifactId>foreign</artifactId></exclusion>
                </exclusions>
                """;
        install("base", "1", "<packaging>pom</packaging>" + managed(dependency("overlap", "7", "")
                + dependency("shared", "7", "<scope>test</scope>" + blocked)));
        install("catalog", "1", "<packaging>pom</packaging>" + managed(dependency("overlap", "55", "")));
        install("overlap", "55", "");
        Path stable = install("overlap", "7", "");
        Path shared = install("shared", "7", dependencies(dependency("foreign", "1", "")));
        install("foreign", "1", "");
        Path app = module("app", "1", parent("base", ""), managed(bom("catalog", "1"))
                + dependencies(dependency("overlap", "", "") + dependency("shared", "", "")));
        Path tests = Files.createDirectories(app.resolve("src/test"));

        ModuleClasspath result = resolver.resolve(project).modules();

        assertThat(result.forFile(app.resolve("App.java")).jars()).containsExactly(stable);
        assertThat(result.forFile(tests.resolve("AppTest.java")).jars()).containsExactly(stable, shared);
    }

    @Test
    public void inheritedDependencyCannotUndoTheExclusionOfAnOverridingDeclaration() throws IOException {
        String blocked = """
                <exclusions>
                  <exclusion><groupId>demo</groupId><artifactId>foreign</artifactId></exclusion>
                </exclusions>
                """;
        install("base", "1", "<packaging>pom</packaging>" + dependencies(dependency("shared", "1", "")));
        Path shared = install("shared", "2", dependencies(dependency("foreign", "1", "")));
        install("foreign", "1", "");
        Path app = module("app", "1", parent("base", ""), dependencies(dependency("shared", "2", blocked)));

        assertThat(resolver.resolve(project).modules().forFile(app.resolve("App.java")).jars()).containsExactly(shared);
    }

    @Test
    public void defaultProfileReplacesBothDirectAndManagedDeclarationsBeforeInheritance() throws IOException {
        String profile = """
                <profiles>
                  <profile>
                    <id>default-settings</id>
                    <activation><activeByDefault>true</activeByDefault></activation>
                    %s
                    %s
                  </profile>
                </profiles>
                """.formatted(managed(dependency("library", "11", "<scope>runtime</scope>")),
                dependencies(dependency("direct", "17", "<scope>test</scope>")));
        Path app = module("client", "1", "", managed(dependency("library", "7", "<scope>test</scope>"))
                + dependencies(dependency("direct", "21", "") + dependency("library", "", "")) + profile);
        Path tests = Files.createDirectories(app.resolve("src/test"));
        install("library", "7", "");
        install("direct", "21", "");
        Path selected = install("library", "11", "");
        Path testOnly = install("direct", "17", "");

        ModuleClasspath result = resolver.resolve(project).modules();

        assertThat(result.forFile(app.resolve("App.java")).jars()).containsExactly(selected);
        assertThat(result.forFile(tests.resolve("AppTest.java")).jars()).containsExactly(testOnly, selected);
    }

    public void assembly(String modules) throws IOException {
        String body = "<packaging>pom</packaging><modules>" + modules + "</modules>";
        Files.writeString(project.resolve("pom.xml"), pom("assembly", "1", "", body));
    }

    public Path catalog(String directory, String version, String selected) throws IOException {
        Path path = Files.createDirectories(project.resolve(directory));
        String contents = "<packaging>pom</packaging>" + managed(dependency("library", selected, ""));
        Files.writeString(path.resolve("pom.xml"), pom("platform", version, "", contents));
        return path;
    }

    public Path importer(String version) throws IOException {
        return module("consumer", "1", "", managed(bom("platform", version)) + dependencies(dependency("library", "", "")));
    }

    @Test
    public void resolvesAnUnpublishedBomOnlyInsideTheCurrentAssemblyAndClearsItAfterScanning() throws IOException {
        assembly("<module>consumer</module><module>versions/pom.xml</module>");
        Path app = importer("2");
        catalog("versions", "2", "7");
        catalog("unlisted", "2", "8");
        Path selected = install("library", "7", "");
        Path latest = install("library", "8", "");

        MavenClasspathResolver.Resolved withCatalog = resolver.resolve(project);
        assertThat(withCatalog.modules().missingModels()).isEmpty();
        ModuleClasspath.Scope exact = withCatalog.modules().forFile(app.resolve("App.java"));
        assertThat(exact.jars()).containsExactly(selected);
        assertThat(exact.estimated()).isEmpty();

        assembly("<module>consumer</module>");
        MavenClasspathResolver.Resolved withoutCatalog = resolver.resolve(project);
        assertThat(withoutCatalog.modules().missingModels()).containsExactly("BOM demo:platform:2");
        assertThat(withoutCatalog.modules().forFile(app.resolve("App.java")).estimated()).containsExactly(latest);
    }

    @Test
    public void duplicateCoordinatesAndDifferentVersionsCannotSilentlyOverrideRepositoryMetadata() throws IOException {
        assembly("<module>consumer</module><module>left</module><module>right</module>");
        Path app = importer("2");
        catalog("left", "2", "7");
        catalog("right", "2", "8");
        install("platform", "2", "<packaging>pom</packaging>" + managed(dependency("library", "4", "")));
        install("library", "7", "");
        install("library", "8", "");
        Path expected = install("library", "4", "");

        assertThat(resolver.resolve(project).modules().forFile(app.resolve("App.java")).jars()).containsExactly(expected);

        catalog("left", "1", "7");
        catalog("right", "3", "8");
        assertThat(resolver.resolve(project).modules().forFile(app.resolve("App.java")).jars()).containsExactly(expected);
    }

    @Test
    public void ciFriendlyVersionsFromTheProjectResolveTheLocalBomButCannotChangeImportedExternalProperties() throws IOException {
        assembly("<module>consumer</module><module>nested</module>");
        module("nested", "1", "", "<packaging>pom</packaging><modules><module>version-set</module></modules>");
        String version = "${revision}${sha1}${changelist}";
        catalog("nested/version-set", version, "5");
        Path config = Files.createDirectories(project.resolve(".mvn")).resolve("maven.config");
        Files.writeString(config, """
                # -Drevision=ignored
                -Drevision=1.2 -Dsha1=-17
                -Dchangelist=-SNAPSHOT
                -Dother.version=4
                """);
        Path app = module("consumer", "1", "", managed(bom("platform", "1.2-17-SNAPSHOT") + bom("external", "1"))
                + dependencies(dependency("library", "", "") + dependency("isolated", "", "")));
        install("external", "1", "<packaging>pom</packaging><properties><revision>6</revision></properties>"
                + managed(dependency("isolated", "${revision}", "")));
        Path local = install("library", "5", "");
        Path external = install("isolated", "6", "");
        install("isolated", "1.2", "");
        install("library", "99", "");

        MavenClasspathResolver.Resolved result = resolver.resolve(project);

        assertThat(result.modules().missingModels()).isEmpty();
        assertThat(result.modules().forFile(app.resolve("App.java")).jars()).containsExactly(local, external);
        assertThat(MavenCiVersions.read(project)).containsOnlyKeys("revision", "sha1", "changelist");
        assertThat(ScanInputs.forSnapshot(Path.of(".mvn/maven.config"))).isTrue();
    }
}
