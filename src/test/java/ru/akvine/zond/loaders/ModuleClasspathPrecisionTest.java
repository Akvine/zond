package ru.akvine.zond.loaders;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.codesmell.DeprecatedLibraryCallRule;
import ru.akvine.zond.rules.flow.BytecodeContracts;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

public class ModuleClasspathPrecisionTest {
    @TempDir
    public Path folder;

    private Path root;
    private Path repository;
    private MavenClasspathResolver resolver;

    @BeforeEach
    public void setup() throws IOException {
        root = Files.createDirectories(folder.resolve("workspace"));
        repository = Files.createDirectories(folder.resolve("repository"));
        resolver = new MavenClasspathResolver(repository, folder.resolve("cache"));
    }

    public String dependency(String name, String version) {
        return "<dependency><groupId>demo</groupId><artifactId>" + name + "</artifactId><version>" + version
                + "</version></dependency>";
    }

    public String management(String version) {
        return "<dependencyManagement><dependencies>" + dependency("lib", version) + "</dependencies></dependencyManagement>";
    }

    public Path install(String name, String version, String dependencies) throws IOException {
        Path directory = Files.createDirectories(repository.resolve("demo").resolve(name).resolve(version));
        String artifact = name + "-" + version;
        Files.writeString(directory.resolve(artifact + ".pom"),
                "<project><groupId>demo</groupId><artifactId>" + name + "</artifactId><version>" + version
                        + "</version><dependencies>" + dependencies + "</dependencies></project>");
        return Files.createFile(directory.resolve(artifact + ".jar"));
    }

    public Path module(String name, String dependencies, String settings) throws IOException {
        Path module = Files.createDirectories(root.resolve(name));
        Files.writeString(module.resolve("pom.xml"), "<project><groupId>demo</groupId><artifactId>" + name
                + "</artifactId><version>1</version>" + settings + "<dependencies>" + dependencies
                + "</dependencies></project>");
        return module;
    }

    public ModuleClasspath.Scope scope(Path module) {
        return resolver.resolve(root).modules().forFile(module.resolve("src/main/java/demo/Read.java"));
    }

    @Test
    public void explicitVersionOverridesLocalManagementAndDoesNotLeakAcrossModules() throws IOException {
        Path first = install("lib", "1", "");
        Path second = install("lib", "2", "");
        Path a = module("a", dependency("lib", "2"), management("1"));
        Path b = module("b", dependency("lib", ""), management("1"));
        assertThat(scope(a).jars()).containsExactly(second);
        assertThat(scope(b).jars()).containsExactly(first);
        assertThat(resolver.resolve(root).jars()).containsExactlyInAnyOrder(first, second);
    }

    @Test
    public void reactorDependencyExportsOnlyReachableLibrariesAndSources() throws IOException {
        Path transitive = install("lib", "2", "");
        install("lib", "1", "");
        Path client = module("client", dependency("shared", "1"), management("2"));
        Path shared = module("shared", dependency("lib", "1"), "");
        Path sibling = module("sibling", "", "");
        assertThat(scope(client).jars()).containsExactly(transitive);
        assertThat(scope(client).sources()).containsExactly(client, shared);
        assertThat(scope(sibling).jars()).isEmpty();
        assertThat(resolver.resolve(root).missing()).isEmpty();
    }

    @Test
    public void otherVersionOfLocalModuleDoesNotReplaceInstalledLibrary() throws IOException {
        Path actual = install("shared", "2", "");
        module("shared", "", "");
        Path consumer = module("client", dependency("shared", "2"), "");
        assertThat(scope(consumer).jars()).containsExactly(actual);
        assertThat(scope(consumer).sources()).containsExactly(consumer);
    }

    @Test
    public void dependencyExclusionIsScopedToItsOwnPath() throws IOException {
        Path common = install("shared", "1", dependency("lib", "1"));
        Path excluded = install("lib", "1", "");
        Path alternate = install("api", "1", dependency("shared", "1"));
        String filtered = dependency("shared", "1").replace("</dependency>",
                "<exclusions><exclusion><groupId>demo</groupId><artifactId>lib</artifactId></exclusion></exclusions></dependency>");
        Path first = module("first", filtered, "");
        Path other = module("other", filtered + dependency("api", "1"), "");
        assertThat(scope(first).jars()).containsExactly(common);
        assertThat(scope(other).jars()).containsExactly(common, alternate, excluded);
    }

    @Test
    public void cyclicModuleGraphTerminatesWithoutDuplicateJars() throws IOException {
        Path jar = install("lib", "1", "");
        Path first = module("first", dependency("other", "1"), "");
        Path other = module("other", dependency("first", "1") + dependency("lib", "1"), "");
        assertThat(scope(first).sources()).containsExactly(first, other);
        assertThat(scope(first).jars()).containsExactly(jar);
    }

    @Test
    public void missingExactVersionCannotFallBackToNewerDownloadedJar() throws IOException {
        install("lib", "2", "");
        Path other = module("other", dependency("lib", "1"), "");
        assertThat(scope(other).jars()).isEmpty();
        assertThat(resolver.resolve(root).missing()).containsExactly("demo:lib:1");
    }

    @Test
    public void missingJarIsReportedEvenWhenPomWasCached() throws IOException {
        Path directory = Files.createDirectories(repository.resolve("demo/lib/1"));
        Files.writeString(directory.resolve("lib-1.pom"), "<project><artifactId>lib</artifactId></project>");
        module("client", dependency("lib", "1"), "");
        assertThat(resolver.resolve(root).missing()).containsExactly("demo:lib:1");
    }

    @Test
    public void rangeRespectsExclusiveUpperBoundAndReportsIncompleteVersionEvidence() throws IOException {
        install("lib", "1.3", "");
        Path actual = install("lib", "1.10", "");
        install("lib", "2.0", "");
        Path client = module("client", dependency("lib", "[1.2,2)"), "");
        assertThat(scope(client).jars()).containsExactly(actual);
        assertThat(scope(client).estimated()).containsExactly(actual);
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.libraries(resolver.resolve(root).modules());
        assertThat(coverage.partial()).isTrue();
        assertThat(coverage.summary()).anyMatch(message -> message.contains("lib-1.10.jar"));
    }

    @Test
    public void gradleProjectIncludesSiblingSourcesAndHonorsCompileLock() throws IOException {
        Path old = install("lib", "1", "");
        Path locked = install("lib", "2", "");
        Path client = Files.createDirectories(root.resolve("client"));
        Path shared = Files.createDirectories(root.resolve("shared"));
        Files.writeString(shared.resolve("build.gradle"), "api 'demo:lib:1'");
        Files.writeString(client.resolve("build.gradle.kts"), "implementation(project(\":shared\"))");
        Files.writeString(client.resolve("gradle.lockfile"),
                "demo:lib:2=compileClasspath,runtimeClasspath\ndemo:lib:3=testCompileClasspath");
        assertThat(scope(shared).jars()).containsExactly(old);
        assertThat(scope(client).jars()).containsExactly(locked);
        assertThat(scope(client).sources()).containsExactly(client, shared);
    }

    @Test
    public void gradleResolvesModulePropertiesSeparately() throws IOException {
        Path old = install("lib", "1", "");
        Path current = install("lib", "2", "");
        for (String version : List.of("1", "2")) {
            Path module = Files.createDirectories(root.resolve(version));
            Files.writeString(module.resolve("gradle.properties"), "libVersion=" + version);
            Files.writeString(module.resolve("build.gradle"), "implementation \"demo:lib:$libVersion\"");
        }
        assertThat(scope(root.resolve("1")).jars()).containsExactly(old);
        assertThat(scope(root.resolve("2")).jars()).containsExactly(current);
    }

    @Test
    public void testLibrariesStayOutOfProductionSourcesInBothBuildSystems() throws IOException {
        Path shared = install("lib", "1", "");
        Path testOnly = install("checks", "1", "");
        Path maven = module("maven", dependency("lib", "1")
                + dependency("checks", "1").replace("</dependency>", "<scope>test</scope></dependency>"), "");
        Path gradle = Files.createDirectories(root.resolve("gradle"));
        Files.writeString(gradle.resolve("build.gradle"), """
                implementation 'demo:lib:1'
                testImplementation 'demo:checks:1'
                """);
        for (Path consumer : List.of(maven, gradle)) {
            Files.createDirectories(consumer.resolve("src/test/java"));
            assertThat(scope(consumer).jars()).containsExactly(shared);
            ModuleClasspath.Scope tests = resolver.resolve(root).modules().forFile(consumer.resolve("src/test/java/Test.java"));
            assertThat(tests.jars()).containsExactly(shared, testOnly);
            assertThat(tests.sources()).containsExactly(consumer.resolve("src/test"), consumer);
        }
    }

    @Test
    public void relativeParentWithUnrelatedCoordinatesCannotInjectVersions() throws IOException {
        Path selected = install("lib", "2", "");
        install("lib", "1", "");
        Files.writeString(root.resolve("pom.xml"), "<project><groupId>demo</groupId><artifactId>foreign</artifactId>"
                + "<version>1</version>" + management("1") + "</project>");
        Path parent = install("parent", "1", "").resolveSibling("parent-1.pom");
        Files.writeString(parent, "<project><groupId>demo</groupId><artifactId>parent</artifactId><version>1</version>"
                + management("2") + "</project>");
        Path child = module("child", dependency("lib", ""), "<parent><groupId>demo</groupId>"
                + "<artifactId>parent</artifactId><version>1</version></parent>");
        assertThat(scope(child).jars()).containsExactly(selected);
    }

    @Test
    public void compositeBuildResolvesPublishedProjectOnlyInsideTheOwningSettings() throws IOException {
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        Path api = Files.createDirectories(workspace.resolve("api"));
        Path consumer = Files.createDirectories(workspace.resolve("consumer"));
        Path shared = Files.createDirectories(workspace.resolve("shared"));
        Path core = Files.createDirectories(shared.resolve("core"));
        Path foreign = Files.createDirectories(root.resolve("foreign"));
        Path external = install("core", "1", "");
        Files.writeString(workspace.resolve("settings.gradle"), """
                include 'api', 'consumer'
                includeBuild 'shared'
                """);
        Files.writeString(shared.resolve("settings.gradle"), """
                include 'core'
                rootProject.children.each { p -> p.buildFileName = "${p.name}.gradle" }
                """);
        Files.writeString(shared.resolve("build.gradle"), "group = 'demo'");
        Files.writeString(core.resolve("core.gradle"), "");
        Files.writeString(api.resolve("build.gradle"), "api 'demo:core:1'");
        Files.writeString(consumer.resolve("build.gradle"), "implementation project(':api')");
        Files.writeString(foreign.resolve("build.gradle"), "api 'demo:core:1'");
        assertThat(scope(consumer).sources()).containsExactly(consumer, api, core);
        assertThat(scope(consumer).jars()).isEmpty();
        assertThat(scope(foreign).jars()).containsExactly(external);
        assertThat(ScanInputs.forSnapshot(Path.of("shared/core/core.gradle"))).isTrue();
        assertThat(ScanInputs.forSnapshot(Path.of("api/gradle.lockfile"))).isTrue();
    }

    public Path library(String version, String type, String value, String annotation) throws IOException {
        Path jar = install("lib", version, "");
        Path directory = Files.createDirectories(folder.resolve("compiled" + version));
        Path java = Files.writeString(directory.resolve("Api.java"), "package ext; public class Api {"
                + annotation + " public static " + type + " read() { return " + value + "; } }");
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", directory.toString(), java.toString())).isZero();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("ext/Api.class"));
            Files.copy(directory.resolve("ext/Api.class"), out);
            out.closeEntry();
        }
        return jar;
    }

    public void consumer(Path module) throws IOException {
        Path directory = Files.createDirectories(module.resolve("src/main/java/demo"));
        Files.writeString(directory.resolve("Use.java"),
                "package demo; import ext.Api; class Use { Object get() { return Api.read(); } }");
    }

    public List<SourceFile> read(FileSystemSourceLoader loader) {
        ScanOptions options = ScanOptions.defaults().withModules(resolver.resolve(root).modules())
                .withThreads(2).withOnlyRules("jr:1").withChangedFiles(Set.of(root)).withMissingDependencies(List.of());
        LoadResult loaded = loader.load(root, file -> true, options.classpath(), options.threadCount(), options.modules());
        assertThat(loaded.failedFiles()).isEmpty();
        assertThat(loaded.failedLibraries()).isEmpty();
        return loaded.sources();
    }

    public MethodCallExpr call(SourceFile source) {
        return source.nodesOf(MethodCallExpr.class).getFirst();
    }

    @Test
    public void twoVersionsOfTheSameApiResolveToDifferentReturnTypesAndContracts() throws IOException {
        library("1", "String", "\"value\"", "@Deprecated");
        library("2", "Integer", "42", "");
        consumer(module("a", dependency("lib", "2"), ""));
        consumer(module("b", dependency("lib", "1"), ""));
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        List<SourceFile> files = read(loader);
        assertThat(call(files.getFirst()).calculateResolvedType().describe()).isEqualTo("java.lang.Integer");
        assertThat(call(files.getLast()).calculateResolvedType().describe()).isEqualTo("java.lang.String");
        DeprecatedLibraryCallRule rule = new DeprecatedLibraryCallRule();
        assertThat(rule.check(files.getFirst())).isEmpty();
        assertThat(rule.check(files.getLast())).hasSize(1);
        module("a", dependency("lib", "1"), "");
        assertThat(rule.check(read(loader).getFirst())).hasSize(1);
    }

    @Test
    public void approximateVersionMayResolveTypeButMustNotAssertAContract() throws IOException {
        library("1", "String", "\"value\"", "@Deprecated");
        consumer(module("a", dependency("lib", ""), ""));
        SourceFile source = read(new FileSystemSourceLoader()).getFirst();
        assertThat(call(source).calculateResolvedType().describe()).isEqualTo("java.lang.String");
        assertThat(source.unit().getData(BytecodeContracts.KEY).annotations(call(source)).deprecated()).isFalse();
    }

    @Test
    public void explicitJarsConfirmEstimatedContractsWithoutReorderingDuplicateEntries() throws IOException {
        Path old = library("1", "String", "\"value\"", "@Deprecated");
        Path current = library("2", "Integer", "42", "");
        Path client = module("client", "", "");
        consumer(client);
        ModuleClasspath.Scope estimated = new ModuleClasspath.Scope(List.of(old, current), List.of(), Set.of(old, current));
        ModuleClasspath modules = new ModuleClasspath(Map.of(client, estimated));
        FileSystemSourceLoader loader = new FileSystemSourceLoader();

        SourceFile first = loader.load(root, file -> true, List.of(old, old, current), 1, modules).sources().getFirst();
        assertThat(call(first).calculateResolvedType().describe()).isEqualTo("java.lang.String");
        assertThat(first.unit().getData(BytecodeContracts.KEY).annotations(call(first)).deprecated()).isTrue();
        SourceFile second = loader.load(root, file -> true, List.of(current, old, current), 1, modules).sources().getFirst();
        assertThat(call(second).calculateResolvedType().describe()).isEqualTo("java.lang.Integer");
        assertThat(second.unit().getData(BytecodeContracts.KEY).annotations(call(second)).deprecated()).isFalse();
    }

    @Test
    public void sourceIndexResolvesOnlyDeclaredModuleWithSameQualifiedName() throws IOException {
        Path one = module("a", "", "");
        Path two = module("b", "", "");
        Path use = module("c", dependency("b", "1"), "");
        for (Path module : List.of(one, two)) {
            Path src = Files.createDirectories(module.resolve("src/main/java/demo"));
            Files.writeString(src.resolve("Value.java"), "package demo; public class Value {}");
        }
        Path src = Files.createDirectories(use.resolve("src/main/java/demo"));
        Files.writeString(src.resolve("Use.java"), "package demo; public class Use { Value result; }");
        SourceFile source = read(new FileSystemSourceLoader()).getLast();
        assertThat(ProjectDeclarations.of(source.unit()).find("Value", source.unit()).orElseThrow()
                .findCompilationUnit().orElseThrow().getStorage().orElseThrow().getPath()).startsWith(two);
    }
}
