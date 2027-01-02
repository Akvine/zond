package ru.akvine.zond.loaders;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.codesmell.DeprecatedLibraryCallRule;
import ru.akvine.zond.rules.flow.BytecodeContracts;
import ru.akvine.zond.rules.logical.LibraryAnnotationContractRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.support.CallOverloads;
import ru.akvine.zond.rules.support.Types;
import ru.akvine.zond.rules.support.retry.RetryPolicy;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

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

    private String variant(String name, String version, String options) {
        return dependency(name, version).replace("</dependency>", options + "</dependency>");
    }

    @Test
    public void missingLibraryIsTrackedForEachConsumerEvenWhenTheCoordinateRepeats() throws IOException {
        Path clean = module("clean", "", "");
        Path shared = module("shared", "", "");
        String absent = dependency("absent", "1");
        Path first = module("first", absent + dependency("shared", "1"), "");
        Path second = module("second", absent, "");
        Path testOnly = module("test-only", variant("absent", "1", "<scope>test</scope>"), "");
        Path tests = Files.createDirectories(testOnly.resolve("src/test"));
        MavenClasspathResolver.Resolved result = resolver.resolve(root);
        assertThat(result.missing()).containsExactly("demo:absent:1");
        for (Path consumer : List.of(first, second, tests)) {
            assertThat(result.modules().modules().get(consumer).missing()).containsExactly("demo:absent:1");
        }
        for (Path independent : List.of(clean, shared, testOnly)) {
            assertThat(result.modules().modules().get(independent).missing()).isEmpty();
        }
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.inputs(new LoadResult(List.of(), List.of()), result.missing());
        coverage.libraries(result.modules());
        assertThat(coverage.partial()).isTrue();
        assertThat(coverage.incompleteUsages(clean.resolve("Clean.java"))).isFalse();
        assertThat(coverage.incompleteUsages(shared.resolve("Api.java"))).isTrue();
        assertThat(coverage.incompleteUsages(first.resolve("First.java"))).isTrue();
        assertThat(coverage.incompleteUsages(testOnly.resolve("Main.java"))).isTrue();
        assertThat(coverage.incompleteUsages(root.resolve("Unknown.java"))).isTrue();
    }

    @Test
    public void importedClasspathKeepsMissingJarsWithTheirSection() throws IOException {
        Path first = module("alpha", "", "");
        Path second = module("beta", "", "");
        Path export = Files.writeString(folder.resolve("classpath.txt"), """
                @module alpha
                @module beta
                missing.jar
                """);
        BuildClasspath.Export selection = BuildClasspath.read(root, export);
        assertThat(selection.modules().modules().get(first).missing()).isEmpty();
        assertThat(selection.modules().modules().get(second).missing()).containsExactly(folder.resolve("missing.jar").toString());
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.libraries(selection.modules());
        assertThat(coverage.incompleteUsages(first.resolve("Clean.java"))).isFalse();
        assertThat(coverage.incompleteUsages(second.resolve("Read.java"))).isTrue();
        coverage.inputs(new LoadResult(List.of(), List.of()), List.of("unassigned.jar"));
        assertThat(coverage.incompleteUsages(first.resolve("Clean.java"))).isTrue();
    }

    @Test
    public void mavenKeepsClassifierVersionsAndManagementSeparateFromMainJar() throws IOException {
        Path main = install("lib", "1", "");
        Path other = install("lib", "2", "");
        Path fixtures = Files.createFile(other.resolveSibling("lib-2-tests.jar"));
        Path classifier = Files.createFile(main.resolveSibling("lib-1-linux.jar"));
        String managed = "<dependencyManagement><dependencies>" + dependency("lib", "1")
                + variant("lib", "2", "<type>test-jar</type>") + "</dependencies></dependencyManagement>";
        Path client = module("app", dependency("lib", "") + variant("lib", "", "<type>test-jar</type>")
                + variant("lib", "1", "<classifier>${platform}</classifier>")
                + variant("lib", "2", "<classifier>windows</classifier>"),
                "<properties><platform>linux</platform></properties>" + managed);

        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        ModuleClasspath.Scope scope = resolved.modules().forFile(client.resolve("Source.java"));
        assertThat(scope.jars()).containsExactly(main, fixtures, classifier);
        assertThat(scope.estimated()).isEmpty();
        assertThat(resolved.missing()).containsExactly("demo:lib:2:windows");
    }

    @Test
    public void mavenDoesNotReplaceClassifiedJarWithReactorSourcesAndExcludesAllVariants() throws IOException {
        module("lib", "", "");
        Path main = install("lib", "1", "");
        Path tests = Files.createFile(main.resolveSibling("lib-1-tests.jar"));
        String classified = variant("lib", "1", "<classifier>tests</classifier>");
        Path parent = install("parent", "1", classified);
        Path client = module("client", classified, "");
        Path filtered = module("filtered", variant("parent", "1", """
                <exclusions><exclusion><groupId>demo</groupId><artifactId>lib</artifactId></exclusion></exclusions>
                """), "");

        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        ModuleClasspath.Scope scope = resolved.modules().forFile(client.resolve("Source.java"));
        assertThat(scope.jars()).containsExactly(tests);
        assertThat(scope.sources()).containsExactly(client);
        assertThat(resolved.modules().forFile(filtered.resolve("Source.java")).jars()).containsExactly(parent);
        assertThat(resolved.missing()).isEmpty();
    }

    @Test
    public void gradleResolvesExactStringAndMapVariantsWithoutSubstitutingMainJar() throws IOException {
        Path main = install("lib", "1", "");
        Path linux = Files.createFile(main.resolveSibling("lib-1-linux.jar"));
        Path tests = Files.createFile(Files.createDirectories(folder.resolve("cache/demo/lib/1/hash"))
                .resolve("lib-1-tests.jar"));
        Files.writeString(root.resolve("gradle.properties"), "os=linux\n");
        Files.writeString(root.resolve("build.gradle"), """
                implementation 'demo:lib:1'
                implementation 'demo:lib:1:tests@jar'
                implementation 'demo:lib:1:unknown'
                implementation 'demo:lib:1@zip'
                implementation group: 'demo', name: 'lib', classifier: os,
                               version: '1', ext: 'jar'
                """);

        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        assertThat(resolved.jars()).containsExactly(main, tests, linux);
        assertThat(resolved.missing()).containsExactlyInAnyOrder("demo:lib:1:unknown", "demo:lib:1@zip");
    }

    @Test
    public void gradleArtifactOnlyUsesLockedVersionAndSkipsTransitives() throws IOException {
        Path lib = install("lib", "1", dependency("leaf", "1"));
        Path tests = Files.createFile(lib.resolveSibling("lib-1-tests.jar"));
        install("leaf", "1", "");
        install("lib", "2", "");
        Files.writeString(root.resolve("gradle.lockfile"), "demo:lib:1=compileClasspath\n");
        Files.writeString(root.resolve("build.gradle.kts"), "implementation(\"demo:lib:2:tests@jar\")\n");

        ModuleClasspath.Scope scope = scope(root);
        assertThat(scope.jars()).containsExactly(tests);
        assertThat(scope.estimated()).isEmpty();
    }

    @Test
    public void gradleExplicitJarIsMissingWhenOnlyPomPackagingExists() throws IOException {
        platform("demo", "platform", "1", "");
        Files.writeString(root.resolve("build.gradle"), "implementation 'demo:platform:1@jar'\n");

        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        assertThat(resolved.jars()).isEmpty();
        assertThat(resolved.missing()).containsExactly("demo:platform:1");
    }

    @Test
    public void gradleMultilineTestClassifierStaysInTestScope() throws IOException {
        Path production = install("production", "1", "");
        Path main = install("lib", "1", "");
        Path fixtures = Files.createFile(main.resolveSibling("lib-1-fixtures.jar"));
        Path tests = Files.createDirectories(root.resolve("src/test"));
        Files.writeString(root.resolve("build.gradle.kts"), """
                testImplementation(
                    group = "demo", name = "lib", version = "1",
                    classifier = "fixtures",
                    ext = "jar"
                )
                implementation("demo:production:1")
                """);

        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        assertThat(resolved.modules().forFile(root.resolve("src/main/App.java")).jars()).containsExactly(production);
        assertThat(resolved.modules().forFile(tests.resolve("AppTest.java")).jars()).containsExactly(production, fixtures);
        assertThat(resolved.missing()).isEmpty();
    }

    @Test
    public void estimatesOnlyFromBinariesWithTheRequestedClassifier() throws IOException {
        Path lib = install("lib", "1", "");
        Path tests = Files.createFile(lib.resolveSibling("lib-1-tests.jar"));
        install("lib", "2", "");
        Path app = module("client", variant("lib", "[1,2]", "<classifier>tests</classifier>"), "");

        ModuleClasspath.Scope scope = scope(app);
        assertThat(scope.jars()).containsExactly(tests);
        assertThat(scope.estimated()).containsExactly(tests);
    }

    @Test
    public void bootJarCannotSupplyAnEstimatedVersionAClassifierOrAPom() throws IOException {
        Path local = install("lib", "1", "");
        Files.createFile(Files.createDirectories(repository.resolve("demo/lib/2")).resolve("lib-2.jar.lastUpdated"));
        Path app = module("app", dependency("lib", "") + variant("lib", "2", "<classifier>tests</classifier>")
                + variant("lib", "2", "<type>pom</type>"), "");
        ByteArrayOutputStream library = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(library)) {
            jar.putNextEntry(new JarEntry("META-INF/maven/demo/lib/pom.properties"));
            jar.write("groupId=demo\nartifactId=lib\nversion=2\n".getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        Path built = Files.createDirectories(app.resolve("target")).resolve("app.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(built))) {
            jar.putNextEntry(new JarEntry("BOOT-INF/lib/lib-2.jar"));
            jar.write(library.toByteArray());
            jar.closeEntry();
        }
        try (BootArtifacts packaged = new BootArtifacts()) {
            MavenClasspathResolver.Resolved resolved = resolver.resolve(root, packaged);
            assertThat(resolved.jars()).containsExactly(local);
            assertThat(resolved.modules().forFile(app.resolve("Source.java")).estimated()).containsExactly(local);
            assertThat(resolved.missing()).containsExactlyInAnyOrder("demo:lib:2:tests", "demo:lib:2");
            assertThat(packaged.resolvedCount()).isZero();
            assertThat(packaged.find("demo", "lib", "2")).isPresent();
        }
    }

    @Test
    public void estimatesOnlyFromAvailableBinariesAcrossBothCaches() throws IOException {
        install("lib", "1", "");
        Path available = Files.createFile(Files.createDirectories(folder.resolve("cache/demo/lib/2/hash"))
                .resolve("lib-2.jar"));
        Files.createFile(Files.createDirectories(repository.resolve("demo/lib/unknown"))
                .resolve("lib-unknown.jar.lastUpdated"));
        Files.createFile(Files.createDirectories(repository.resolve("demo/lib/3")).resolve("lib-3.pom"));
        Files.createFile(Files.createDirectories(folder.resolve("cache/demo/lib/4/hash")).resolve("lib-4-sources.jar"));
        Path client = module("client", dependency("lib", ""), "");
        Path bounded = module("bounded", dependency("lib", "[2,4]"), "");
        module("exact", dependency("lib", "3"), "");
        module("outside", dependency("lib", "[3,5)"), "");

        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        for (Path consumer : List.of(client, bounded)) {
            ModuleClasspath.Scope scope = resolved.modules().forFile(consumer.resolve("Source.java"));
            assertThat(scope.jars()).containsExactly(available);
            assertThat(scope.estimated()).containsExactly(available);
        }
        assertThat(resolved.missing()).containsExactlyInAnyOrder("demo:lib:3", "demo:lib");
    }

    @Test
    public void usesJmixPlatformInDeclaredProjectsOnlyAndFollowsItsImportedBom() throws IOException {
        Path exact = install("lib", "1", "");
        Path fallback = install("lib", "2", "");
        platform("demo", "base", "8", dependency("lib", "1"));
        platform("io.jmix.bom", "jmix-bom", "1.3.0", """
                <dependency>
                    <groupId>demo</groupId><artifactId>base</artifactId><version>8</version>
                    <type>pom</type><scope>import</scope>
                </dependency>
                """);
        Files.writeString(root.resolve("settings.gradle"), "include 'addon', 'dynamic'\n");
        Files.writeString(root.resolve("build.gradle"), """
                subprojects {
                    apply plugin: 'io.jmix'
                    repositories { maven { url = 'https://example.test/maven' } }
                    jmix { bomVersion = '1.3.0' }
                }
                """);
        Path addon = Files.createDirectory(root.resolve("addon"));
        Path dynamic = Files.createDirectory(root.resolve("dynamic"));
        Path unrelated = Files.createDirectory(root.resolve("unrelated"));
        Path single = Files.createDirectory(root.resolve("single"));
        Files.writeString(addon.resolve("build.gradle"), "api 'demo:lib'\n");
        Files.writeString(dynamic.resolve("build.gradle"), """
                jmix.bomVersion = '1.3.0' + qualifier
                api 'demo:lib'
                """);
        Files.writeString(unrelated.resolve("build.gradle"), """
                // jmix { bomVersion = '1.3.0' }
                /* jmix { bomVersion = '1.3.0' } */
                other { bomVersion = '1.3.0' }
                implementation 'demo:lib'
                """);
        Files.writeString(single.resolve("gradle.properties"), "jmixVersion=1.3.0\n");
        Files.writeString(single.resolve("build.gradle.kts"), """
                jmix {
                    bomVersion = "$jmixVersion"
                }
                implementation("demo:lib")
                """);

        ModuleClasspath modules = resolver.resolve(root).modules();
        for (Path module : List.of(addon, single)) {
            ModuleClasspath.Scope scope = modules.forFile(module.resolve("Sample.java"));
            assertThat(scope.jars()).containsExactly(exact);
            assertThat(scope.estimated()).isEmpty();
        }
        assertThat(modules.forFile(unrelated.resolve("Sample.java")).estimated()).containsExactly(fallback);
        assertThat(modules.forFile(dynamic.resolve("Sample.java")).estimated()).containsExactly(fallback);
    }

    @Test
    public void testPlatformGovernsDirectAndTransitiveVersionsWithoutAffectingMain() throws IOException {
        Path production = install("lib", "1", "");
        Path runner = install("runner", "2", dependency("helper", "1"));
        Path testing = install("lib", "3", "");
        install("runner", "4", "");
        install("helper", "1", "");
        Path helper = install("helper", "2", "");
        platform("demo", "testing", "5",
                dependency("lib", "3") + dependency("runner", "2") + dependency("helper", "2"));
        Files.createDirectories(root.resolve("src/test/java"));
        Files.writeString(root.resolve("build.gradle"), """
                implementation platform('demo:main:1')
                implementation 'demo:lib'
                testImplementation platform("demo:testing:5")
                testImplementation 'demo:runner'
                """);
        platform("demo", "main", "1", dependency("lib", "1"));

        MavenClasspathResolver.Resolved result = resolver.resolve(root);
        assertThat(result.missing()).isEmpty();
        ModuleClasspath.Scope main = result.modules().forFile(root.resolve("src/main/java/App.java"));
        ModuleClasspath.Scope tests = result.modules().forFile(root.resolve("src/test/java/AppTest.java"));
        assertThat(main.jars()).containsExactly(production);
        assertThat(tests.jars()).containsExactly(testing, runner, helper);
        assertThat(tests.estimated()).isEmpty();
    }

    private void platform(String group, String name, String version, String constraints) throws IOException {
        Path directory = Files.createDirectories(folder.resolve("cache").resolve(group)
                .resolve(name).resolve(version).resolve("pom-hash"));
        Files.writeString(directory.resolve(name + "-" + version + ".pom"),
                "<project><groupId>" + group + "</groupId><artifactId>" + name + "</artifactId><version>"
                        + version + "</version><packaging>pom</packaging><dependencyManagement><dependencies>"
                        + constraints + "</dependencies></dependencyManagement></project>");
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
    public void gradleSelectsHigherNumericRequestsWithinTheSameClasspathWithoutALock() throws IOException {
        Path older = install("lib", "1.9", "");
        Path newer = install("lib", "1.10", "");
        Files.createDirectories(root.resolve("src/test/java"));
        Files.writeString(root.resolve("build.gradle"), """
                implementation 'demo:lib:1.9'
                testImplementation 'demo:lib:1.10'
                """);
        ModuleClasspath scopes = resolver.resolve(root).modules();
        assertThat(scopes.forFile(root.resolve("src/main/java/App.java")).jars()).containsExactly(older);
        ModuleClasspath.Scope tests = scopes.forFile(root.resolve("src/test/java/AppTest.java"));
        assertThat(tests.jars()).containsExactly(newer);
        assertThat(tests.estimated()).isEmpty();

        Files.writeString(root.resolve("build.gradle"), """
                implementation 'demo:lib:1.10'
                implementation 'demo:lib:1.9'
                """);
        assertThat(scope(root).jars()).containsExactly(newer);
    }

    @Test
    public void conflictingGradleQualifiersCannotSupplyExactBytecodeContractsWithoutALock() throws IOException {
        Path first = install("lib", "1.0-beta", "");
        Path second = install("lib", "1.0-rc", "");
        Files.writeString(root.resolve("build.gradle"), """
                implementation 'demo:lib:1.0-beta'
                implementation 'demo:lib:1.0-rc'
                """);
        ModuleClasspath.Scope ambiguous = scope(root);
        assertThat(ambiguous.jars()).containsExactly(first);
        assertThat(ambiguous.estimated()).containsExactly(first);

        Files.writeString(root.resolve("gradle.lockfile"), "demo:lib:1.0-rc=compileClasspath\n");
        ModuleClasspath.Scope resolved = scope(root);
        assertThat(resolved.jars()).containsExactly(second);
        assertThat(resolved.estimated()).isEmpty();
    }

    @Test
    public void compileAndTestLocksSelectDifferentVersionsOfTheSameDependency() throws IOException {
        Path production = install("lib", "1", "");
        Path testing = install("lib", "2", "");
        Path shared = install("shared", "3", "");
        Files.createDirectories(root.resolve("src/test/java"));
        Files.writeString(root.resolve("build.gradle"), """
                implementation 'demo:lib:1'
                implementation 'demo:shared'
                testImplementation 'demo:lib:2'
                """);
        Files.writeString(root.resolve("gradle.lockfile"), """
                demo:lib:1=compileClasspath
                demo:lib:2=testCompileClasspath
                demo:lib:9=testRuntimeClasspath
                demo:shared:3=compileClasspath,testCompileClasspath
                """);
        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        assertThat(resolved.missing()).isEmpty();
        ModuleClasspath.Scope main = resolved.modules().forFile(root.resolve("src/main/java/App.java"));
        ModuleClasspath.Scope tests = resolved.modules().forFile(root.resolve("src/test/java/AppTest.java"));
        assertThat(main.jars()).containsExactly(production, shared);
        assertThat(tests.jars()).containsExactly(testing, shared);
        assertThat(main.estimated()).isEmpty();
        assertThat(tests.estimated()).isEmpty();
    }

    @Test
    public void gradleLocksAndMissingPlatformsCannotChangeMavenModelInTheSameDirectory() throws IOException {
        install("lib", "1", "");
        Path maven = install("lib", "2", "");
        Path client = module("app", dependency("lib", "2"), "");
        Files.createDirectories(client.resolve("src/test/java"));
        Files.writeString(client.resolve("build.gradle"), """
                implementation platform('demo:unused:1')
                implementation 'demo:lib:1'
                """);
        Files.writeString(client.resolve("gradle.lockfile"), "demo:lib:1=compileClasspath,testCompileClasspath\n");
        ModuleClasspath modules = resolver.resolve(root).modules();
        assertThat(modules.forFile(client.resolve("src/main/java/App.java")).jars()).containsExactly(maven);
        assertThat(modules.forFile(client.resolve("src/test/java/AppTest.java")).jars()).containsExactly(maven);
        assertThat(modules.missingModels()).isEmpty();
    }

    @Test
    public void multilineTestPlatformNeverGovernsProduction() throws IOException {
        Path production = install("lib", "1", "");
        Path testing = install("lib", "2", "");
        platform("demo", "main", "1", dependency("lib", "1"));
        platform("demo", "tests", "2", dependency("lib", "2"));
        Files.createDirectories(root.resolve("src/test/java"));
        for (String platform : List.of("platform", "enforcedPlatform")) {
            Files.writeString(root.resolve("build.gradle.kts"), """
                    testImplementation(
                        %s(
                            "demo:tests:2"
                        )
                    )
                    implementation(platform("demo:main:1"))
                    implementation("demo:lib")
                    """.formatted(platform));
            ModuleClasspath modules = resolver.resolve(root).modules();
            assertThat(modules.forFile(root.resolve("src/main/java/App.java")).jars()).containsExactly(production);
            assertThat(modules.forFile(root.resolve("src/test/java/AppTest.java")).jars()).containsExactly(testing);
            assertThat(modules.missingModels()).isEmpty();
        }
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

    @Test
    public void projectEdgesRespectTestClasspathRemappingAndJavaLibraryVisibility() throws IOException {
        Path app = gradleModule("app", """
                implementation(projects.apps.publicApi)
                testImplementation(project(path = ":test-fixtures"))
                runtimeOnly(project(":runtime"))
                """);
        Files.createDirectories(app.resolve("src/test/java"));
        Path api = gradleModule("modules/facade", """
                api(project(":ports"))
                implementation(projects.internal)
                implementation("demo:engine:1")
                compileOnlyApi("demo:annotations:1")
                """);
        Path internal = gradleModule("internal", "");
        Path ports = gradleModule("ports", "");
        Path fixtures = gradleModule("support/fixtures", "");
        gradleModule("runtime", "");
        Path annotations = install("annotations", "1", "");
        Path engine = install("engine", "1", "");
        Files.writeString(root.resolve("settings.gradle.kts"), """
                include(
                    ":app", ":apps:public-api", ":internal", ":ports", ":test-fixtures", ":runtime"
                )
                project(":apps:public-api").projectDir = file("modules/facade")
                project(":test-fixtures").projectDir = File(rootDir, "support/fixtures")
                """);
        ModuleClasspath scopes = resolver.resolve(root).modules();
        ModuleClasspath.Scope main = scopes.forFile(app.resolve("src/main/java/Main.java"));
        assertThat(main.sources()).containsExactly(app, api, ports);
        assertThat(main.jars()).containsExactly(annotations);
        ModuleClasspath.Scope tests = scopes.forFile(app.resolve("src/test/java/MainTest.java"));
        assertThat(tests.sources()).containsExactlyInAnyOrder(app.resolve("src/test"), app, api, fixtures, ports);
        assertThat(tests.jars()).containsExactly(annotations);
        assertThat(scope(api).sources()).containsExactlyInAnyOrder(api, ports, internal);
        assertThat(scope(api).jars()).containsExactlyInAnyOrder(engine, annotations);
    }

    @Test
    public void ambiguousAccessorAndPathOutsideTheWorkspaceCannotChooseAnotherProject() throws IOException {
        Path app = gradleModule("app", "implementation(projects.apiCore); api(project(':bad'))");
        gradleModule("api-core", "");
        gradleModule("api_core", "");
        gradleModule("bad", "");
        Files.writeString(root.resolve("settings.gradle"), """
                include ':app', ':api-core', ':api_core', ':bad'
                project(':bad').projectDir = new File(settingsDir, '../other')
                """);
        assertThat(scope(app).sources()).containsExactly(app);
    }

    public Path gradleModule(String name, String script) throws IOException {
        Path path = Files.createDirectories(root.resolve(name));
        Files.writeString(path.resolve("build.gradle.kts"), "dependencies {\n" + script + "\n}");
        return path;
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

    public void retryLibrary(String version, String api) throws IOException {
        apiLibrary(version, "org.springframework.retry.annotation", "Retryable",
                "public @interface Retryable { " + api + " }");
    }

    public void apiLibrary(String version, String owner, String type, String body) throws IOException {
        Path jar = install("lib", version, "");
        Path directory = Files.createDirectories(folder.resolve("compiled" + version));
        Path java = Files.writeString(directory.resolve(type + ".java"), "package " + owner + "; " + body);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-d", directory.toString(), java.toString())).isZero();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Implementation-Version", version + ".0");
        manifest.getMainAttributes().putValue("Bundle-Version", "1234.1");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            String name = owner.replace('.', '/') + "/" + type + ".class";
            out.putNextEntry(new JarEntry(name));
            Files.copy(directory.resolve(name), out);
            out.closeEntry();
        }
    }

    public void retryClient(String moduleName, String version, String source) throws IOException {
        Path client = module(moduleName, dependency("lib", version), "");
        Path directory = Files.createDirectories(client.resolve("src/main/java/demo"));
        Files.writeString(directory.resolve("Use.java"), "package demo; " + source);
    }

    @Test
    public void annotationDefaultsFollowSelectedBytecodeDespiteTheSameJavaSource() throws IOException {
        retryLibrary("1", "int maxAttempts() default 1;");
        retryLibrary("2", "int maxAttempts() default 4;");
        String client = "import org.springframework.retry.annotation.*; class Use {"
                + " @Retryable public void send() {} @Retryable(maxAttempts=6) public void fetch() {} }";
        retryClient("a", "1", client);
        retryClient("b", "2", client);
        List<SourceFile> sources = read(new FileSystemSourceLoader());
        assertThat(sources).hasSize(2);
        assertThat(sources.getFirst().nodesOf(MethodDeclaration.class)).extracting(RetryPolicy::of)
                .extracting(RetryPolicy::attempts).containsExactly(1L, 6L);
        assertThat(sources.getLast().nodesOf(MethodDeclaration.class)).extracting(RetryPolicy::of)
                .extracting(RetryPolicy::attempts).containsExactly(4L, 6L);
    }

    @Test
    public void annotationContractChecksOnlyAnExactVersionAndIgnoresShadowing() throws IOException {
        retryLibrary("1", "int limit(); int value() default 1;");
        retryLibrary("2", "int maxAttempts() default 3;");
        String client = "import org.springframework.retry.annotation.Retryable; class Use {"
                + " @Retryable(maxAttempts=4) public void send() {} }";
        retryClient("a", "1", client);
        retryClient("b", "2", client);
        retryClient("c", "1", "import org.springframework.retry.annotation.*; "
                + "@interface Retryable {} @Retryable class Use {}");
        retryClient("d", "", "import org.springframework.retry.annotation.Retryable; @Retryable(4) class Use {}");
        retryClient("e", "1", "@org.springframework.retry.annotation.Retryable(4) class Use {}");
        retryClient("f", "1", "@org.springframework.retry.annotation.Retryable(limit=4) class Use {}");
        List<SourceFile> sources = read(new FileSystemSourceLoader());
        assertThat(sources).hasSize(6);
        LibraryAnnotationContractRule rule = new LibraryAnnotationContractRule();
        assertThat(rule.check(sources.get(0))).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("1.0", "maxAttempts", "limit").doesNotContain("1234.1"));
        assertThat(rule.check(sources.get(1))).isEmpty();
        assertThat(rule.check(sources.get(2))).isEmpty();
        assertThat(rule.check(sources.get(3))).isEmpty();
        assertThat(rule.check(sources.get(4))).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("limit").doesNotContain("value"));
        assertThat(rule.check(sources.get(5))).isEmpty();
    }

    @Test
    public void statelessSessionBehaviorFollowsTheManifestInEachModule() throws IOException {
        String api = "public interface StatelessSession { Object get(Class<?> type, Object id); void update(Object row); }";
        String client = """
                import org.hibernate.StatelessSession;
                class Use {
                    public void fetch(StatelessSession session, long[] keys) {
                        for (long key : keys) { session.get(String.class, key); }
                    }
                    public void save(StatelessSession session, Object[] input) {
                        for (Object row : input) { session.update(row); }
                    }
                }
                """;
        for (String version : List.of("6.6", "7.0")) {
            apiLibrary(version, "org.hibernate", "StatelessSession", api);
            retryClient(version.startsWith("6") ? "legacy" : "modern", version, client);
        }
        Files.writeString(root.resolve("application.properties"), "spring.jpa.properties.hibernate.jdbc.batch_size=32");
        ScanContext context = new ScanContext(root, read(new FileSystemSourceLoader()),
                new FileSystemConfigLoader().load(root), List.of());
        RepositoryCallInLoopRule rule = new RepositoryCallInLoopRule(21);
        assertThat(rule.checkContext(context)).hasSize(4)
                .anySatisfy(issue -> assertThat(issue.message()).contains("Hibernate 6", "нет кэша второго уровня"))
                .anySatisfy(issue -> assertThat(issue.message()).contains("Hibernate 7", "долю промахов"))
                .anySatisfy(issue -> assertThat(issue.message()).contains("Hibernate 7", "batch_size не действует"));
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

    @Test
    public void importedClasspathPreservesOrderAndDoesNotLeakTestLibraries() throws IOException {
        Path older = library("1", "String", "\"value\"", "@Deprecated");
        Path newer = library("2", "Integer", "42", "");
        Path app = module("app", "", "");
        consumer(app);
        Path tests = Files.createDirectories(app.resolve("src/test/java/demo"));
        Files.writeString(tests.resolve("TestUse.java"),
                "package demo; import ext.Api; class TestUse { Object read() { return Api.read(); } }");
        Path consumer = module("client", "", "");
        consumer(consumer);
        Path classes = folder.resolve("compiled1");
        Path export = Files.writeString(folder.resolve("classpath.txt"), "\ufeff# exported\n"
                + "@module app\n" + newer + ";" + older + ";" + newer + "\n"
                + "@test app\n" + older + "\n" + newer + "\n"
                + "@module client\n@source app\n" + classes.getFileName() + "\nmissing.jar\n");
        BuildClasspath.Export cp = BuildClasspath.read(root, export);
        assertThat(cp.entries()).isEqualTo(3);
        assertThat(cp.modules().forFile(app.resolve("src/main/java/demo/Use.java")).jars())
                .containsExactly(newer, older);
        assertThat(cp.modules().forFile(tests.resolve("TestUse.java")).sources()).containsExactly(app);
        assertThat(cp.missing()).containsExactly(folder.resolve("missing.jar").toString());
        LoadResult result = new FileSystemSourceLoader().load(root, path -> true, List.of(), 3, cp.modules());
        assertThat(result.failedLibraries()).isEmpty();
        assertThat(result.sources()).hasSize(3);
        for (SourceFile source : result.sources()) {
            boolean main = source.path().startsWith(app.resolve("src/main"));
            assertThat(call(source).calculateResolvedType().describe()).as(source.path().toString())
                    .isEqualTo(main ? "java.lang.Integer" : "java.lang.String");
            assertThat(new DeprecatedLibraryCallRule().check(source)).hasSize(main ? 0 : 1);
        }
    }

    @Test
    public void plainMavenAndGradleExportsSupportSpacesAndDriveLetters() throws IOException {
        assertThat(BuildClasspath.entries("C:\\repo one\\dep.jar;D:\\build\\classes"))
                .containsExactly("C:\\repo one\\dep.jar", "D:\\build\\classes");
        assertThat(BuildClasspath.entries("C:\\one\\dep.jar")).containsExactly("C:\\one\\dep.jar");
        assertThat(BuildClasspath.entries("/repo/first.jar:/repo/second path.jar"))
                .containsExactly("/repo/first.jar", "/repo/second path.jar");
        Path one = library("1", "String", "\"abc\"", "");
        Path two = library("2", "Integer", "42", "");
        Path file = Files.writeString(folder.resolve("maven.txt"), one + ";" + two);
        assertThat(BuildClasspath.read(root, file).modules().forFile(root.resolve("A.java")).jars())
                .containsExactly(one, two);
        Files.writeString(file, two + "\n" + one);
        assertThat(BuildClasspath.read(root, file).modules().forFile(root.resolve("A.java")).jars())
                .containsExactly(two, one);
    }

    @Test
    public void rejectsBrokenExportsAndModuleEscapesInsteadOfUsingAnotherClasspath() throws IOException {
        Path file = Files.writeString(folder.resolve("invalid.txt"), "@module ../\nmissing.jar");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BuildClasspath.read(root, file))
                .isInstanceOf(IllegalArgumentException.class);
        Files.writeString(file, " \n# no classpath");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BuildClasspath.read(root, file))
                .isInstanceOf(IllegalArgumentException.class);
        Files.writeString(file, "@unknown data");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BuildClasspath.read(root, file))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void staticImportsAndInheritedMethodsResolveWithinTheSelectedClasspath() throws IOException {
        apiLibrary("1", "ext", "Api", """
                public class Api {
                    public static String choose(int key) { return ""; }
                    public static Long choose(String key) { return 7L; }
                }
                """);
        apiLibrary("2", "ext", "Api", "public class Api { public static Integer choose(int key) { return 2; } }");
        Path sources = Files.createDirectories(module("a", dependency("lib", "1"), "").resolve("src/main/java/demo"));
        String imports = "package demo; import static ext.Api.choose; ";
        Files.writeString(sources.resolve("First.java"), imports + "class First { Object a() { return choose(1); } }");
        Files.writeString(sources.resolve("Next.java"), imports
                + "class Next { Object a() { return choose(2); } Object b() { return choose(\"2\"); } }");
        Files.writeString(sources.resolve("Other.java"), imports + """
                class Other {
                    public boolean choose(int key) { return true; }
                    public boolean test() { return choose(1); }
                }
                """);
        Files.writeString(sources.resolve("Special.java"), imports
                + "class Special extends Other { boolean testAgain() { return choose(1); } }");
        Files.writeString(sources.resolve("Wild.java"), "package demo; import static ext.Api.*; "
                + "class Wild { Object a() { return choose(3); } }");
        retryClient("b", "2", "import static ext.Api.choose; class Use { Object a() { return choose(1); } }");
        List<SourceFile> files = read(new FileSystemSourceLoader());
        assertThat(files).hasSize(6);
        MethodCallExpr first = call(files.get(0));
        MethodCallExpr next = call(files.get(1));
        CallOverloads table = CallOverloads.forOwner(first, true);
        assertThat(table).isNotNull().isNotSameAs(CallOverloads.forOwner(next, true));
        assertThat(Types.bytecodeMethod(next).orElseThrow().getReturnType().describe()).isEqualTo("java.lang.String");
        assertThat(Types.bytecodeMethod(first).orElseThrow().getReturnType().describe()).isEqualTo("java.lang.String");
        MethodCallExpr otherType = files.get(1).nodesOf(MethodCallExpr.class).getLast();
        assertThat(Types.bytecodeMethod(otherType).orElseThrow().getReturnType().describe()).isEqualTo("java.lang.Long");
        for (int i = 2; i < files.size(); i++) {
            assertThat(CallOverloads.forOwner(call(files.get(i)), true)).isNotSameAs(table);
        }
        assertThat(Types.bytecodeMethod(call(files.get(2))).orElseThrow().getReturnType().describe()).isEqualTo("boolean");
        assertThat(Types.bytecodeMethod(call(files.get(3))).orElseThrow().getReturnType().describe()).isEqualTo("boolean");
        assertThat(Types.bytecodeMethod(call(files.getLast())).orElseThrow().getReturnType().describe())
                .isEqualTo("java.lang.Integer");
        MethodCallExpr cloned = files.getFirst().unit().clone().findFirst(MethodCallExpr.class).orElseThrow();
        assertThat(CallOverloads.forOwner(cloned, true)).isNotSameAs(table);
    }

    @Test
    public void libraryFactoriesRetainOverloadAndArgumentTypesInEachCaller() throws IOException {
        apiLibrary("1", "ext", "Api", """
                public class Api {
                    public static Api open(Class<?> type) { return new Api(); }
                    public static Api open(String name) { return new Api(); }
                    public String label(int index) { return "item"; }
                    public long label(Class<?> type) { return 1L; }
                }
                """);
        String pattern = """
                package %s;
                import static ext.Api.open;
                class %s {
                    public void run(Class<?> type, Object name) {
                        open(type).label(1);
                        open(String.class).label(2);
                        open((String) name).label(String.class);
                    }
                }
                """;
        Path sources = Files.createDirectories(module("client", dependency("lib", "1"), "").resolve("src/main/java"));
        for (String name : List.of("Alice", "Bob", "Carol")) {
            String group = name.equals("Carol") ? "separate" : "demo";
            Path location = Files.createDirectories(sources.resolve(group));
            Files.writeString(location.resolve(name + ".java"), pattern.formatted(group, name));
        }
        List<SourceFile> files = read(new FileSystemSourceLoader());
        assertThat(files).hasSize(3);
        List<MethodCallExpr> labels = files.stream().flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .filter(site -> site.getNameAsString().equals("label")).toList();
        assertThat(labels.stream().map(Types::bytecodeMethod).map(target -> target.orElseThrow().getReturnType().describe()))
                .containsExactly("java.lang.String", "java.lang.String", "long", "java.lang.String", "java.lang.String",
                        "long", "java.lang.String", "java.lang.String", "long");
        List<MethodCallExpr> factories = labels.stream().map(label -> label.getScope().orElseThrow().asMethodCallExpr())
                .toList();
        assertThat(factories.stream().map(Types::bytecodeMethod).map(target -> target.orElseThrow().getSignature()))
                .containsExactly("open(java.lang.Class<?>)", "open(java.lang.Class<?>)", "open(java.lang.String)",
                        "open(java.lang.Class<?>)", "open(java.lang.Class<?>)", "open(java.lang.String)",
                        "open(java.lang.Class<?>)", "open(java.lang.Class<?>)", "open(java.lang.String)");
    }
}
