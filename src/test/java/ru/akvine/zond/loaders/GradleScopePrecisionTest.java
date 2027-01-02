package ru.akvine.zond.loaders;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.parsers.GradleScript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class GradleScopePrecisionTest {
    @TempDir
    public Path folder;
    private Path root;
    private Path repository;
    private MavenClasspathResolver resolver;

    @BeforeEach
    public void prepare() throws IOException {
        root = Files.createDirectory(folder.resolve("workspace"));
        repository = Files.createDirectory(folder.resolve("local"));
        resolver = new MavenClasspathResolver(repository, folder.resolve("cache"));
    }

    public Path install(String name, String version) throws IOException {
        Path directory = Files.createDirectories(repository.resolve("lib").resolve(name).resolve(version));
        return Files.createFile(directory.resolve(name + "-" + version + ".jar"));
    }

    public Path child(String name, String text) throws IOException {
        Path module = Files.createDirectories(root.resolve(name));
        Files.createDirectories(module.resolve("src/test/java"));
        if (!text.isEmpty()) {
            Files.writeString(module.resolve("build.gradle.kts"), text);
        }
        return module;
    }

    public ModuleClasspath.Scope main(ModuleClasspath modules, Path directory) {
        return modules.forFile(directory.resolve("src/main/java/Sample.java"));
    }

    public ModuleClasspath.Scope test(ModuleClasspath modules, Path directory) {
        return modules.forFile(directory.resolve("src/test/java/SampleTest.java"));
    }

    @Test
    public void scopedReaderKeepsQuotedBracesAndIgnoresComments() {
        String script = """
                // allprojects { dependencies { implementation("lib:hidden:1") } }
                subprojects { dependencies {
                    testImplementation("lib:module:1") { exclude(group = "{x}") }
                } }
                """;
        List<GradleScript.Scoped> statements = GradleScript.scoped(script);
        assertThat(statements).extracting(GradleScript.Scoped::statement)
                .containsExactlyElementsOf(GradleScript.read(script.lines()::iterator));
        assertThat(statements.getLast().blocks())
                .containsExactly("subprojects", "dependencies", "testImplementation(\"lib:module:1\")");
        assertThat(GradleScript.scoped("subprojects {".repeat(900) + " implementation('lib:hidden:1')"))
                .noneMatch(item -> item.statement().text().startsWith("implementation"));
    }

    @Test
    public void appliesOnlyTheSelectedRootBlocksAndSupportsChildrenWithoutScripts() throws IOException {
        Path common = install("common", "1");
        Path all = install("all", "1");
        Path only = install("adapter", "1");
        Path local = install("local", "1");
        Path tests = install("tests", "1");
        Files.writeString(root.resolve("settings.gradle.kts"), """
                include("lib-core", "lib-web", "tools")
                """);
        Files.writeString(root.resolve("build.gradle.kts"), """
                val libraries = subprojects.filter { it.name.startsWith("lib-") }
                dependencies { implementation("lib:local:1") }
                allprojects { dependencies { implementation("lib:all:1") } }
                subprojects { dependencies { api("lib:common:1") } }
                configure(libraries) { dependencies { testImplementation("lib:tests:1") } }
                project(":lib-web") { dependencies { implementation("lib:adapter:1") } }
                configure(dynamicProjects) { dependencies { api("lib:unknown:1") } }
                """);
        Path core = child("lib-core", "");
        Path web = child("lib-web", "plugins { java }");
        Path tools = child("tools", "");
        Path separate = child("separate", "plugins { java }");
        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        ModuleClasspath scopes = resolved.modules();
        assertThat(resolved.missing()).isEmpty();
        assertThat(main(scopes, root).jars()).containsExactlyInAnyOrder(all, local);
        assertThat(main(scopes, web).jars()).containsExactlyInAnyOrder(all, common, only);
        assertThat(main(scopes, core).jars()).containsExactlyInAnyOrder(all, common);
        assertThat(test(scopes, core).jars()).containsExactlyInAnyOrder(all, common, tests);
        assertThat(test(scopes, tools).jars()).containsExactlyInAnyOrder(all, common);
        assertThat(test(scopes, separate).jars()).isEmpty();
    }

    @Test
    public void handlesProjectNameFiltersWithExceptionsWithoutCrossingBuilds() throws IOException {
        Path lib = install("support", "2");
        Path ordinary = install("ordinary", "1");
        Files.writeString(root.resolve("settings.gradle"), "include 'domain', 'tools-app', 'platform'");
        Files.writeString(root.resolve("build.gradle"), """
                ext { services = subprojects.findAll { !it.name.startsWith('tools-') } }
                configure([rootProject] + services) { project ->
                    dependencies { testImplementation 'lib:support:2' }
                }
                configure(allprojects - project(':platform')) {
                    dependencies { compileOnly 'lib:ordinary:1' }
                }
                """);
        Files.createDirectories(root.resolve("src/test"));
        Path domain = child("domain", "");
        Path tools = child("tools-app", "");
        Path platform = child("platform", "");
        Path isolated = child("other/isolated", "plugins { java }");
        Files.writeString(root.resolve("other/settings.gradle"), "include 'isolated'");
        ModuleClasspath scopes = resolver.resolve(root).modules();
        assertThat(test(scopes, root).jars()).containsExactlyInAnyOrder(ordinary, lib);
        assertThat(test(scopes, domain).jars()).containsExactlyInAnyOrder(ordinary, lib);
        assertThat(test(scopes, tools).jars()).containsExactly(ordinary);
        assertThat(test(scopes, platform).jars()).containsExactly(lib);
        assertThat(test(scopes, isolated).jars()).isEmpty();
    }

    @Test
    public void compileScopesDistinguishTheFixtureItsClientsAndProductionCode() throws IOException {
        Path api = install("contract", "1");
        Path fixtureApi = install("shared", "1");
        Path privateHelper = install("helper", "9");
        Path testOnly = install("probe", "1");
        Files.writeString(root.resolve("settings.gradle"), "include 'model', 'suite', 'third'");
        Path model = child("model", """
                plugins { id("java-test-fixtures") }
                dependencies {
                    api("lib:contract:1")
                    testFixturesApi("lib:shared:1")
                    testFixturesImplementation("lib:helper")
                    testImplementation("lib:probe:1")
                }
                """);
        Files.writeString(model.resolve("gradle.lockfile"), "lib:helper:9=testFixturesCompileClasspath\n");
        Path fixtures = Files.createDirectories(model.resolve("src/testFixtures"));
        Path suite = child("suite", "dependencies { testImplementation(testFixtures(project(\":model\"))) }");
        Path third = child("third", "dependencies { testImplementation(projects.model) }");
        MavenClasspathResolver.Resolved project = resolver.resolve(root);
        ModuleClasspath scopes = project.modules();
        assertThat(project.missing()).isEmpty();
        assertThat(main(scopes, model).jars()).containsExactly(api);
        assertThat(scopes.modules().get(fixtures).jars()).containsExactlyInAnyOrder(api, fixtureApi, privateHelper);
        assertThat(scopes.modules().get(fixtures).estimated()).isEmpty();
        assertThat(test(scopes, model).jars()).containsExactlyInAnyOrder(api, fixtureApi, testOnly);
        assertThat(test(scopes, suite).jars()).containsExactlyInAnyOrder(api, fixtureApi);
        assertThat(test(scopes, suite).sources()).contains(model, fixtures);
        assertThat(main(scopes, suite).jars()).isEmpty();
        assertThat(test(scopes, third).jars()).containsExactly(api);
        assertThat(test(scopes, third).sources()).doesNotContain(fixtures);
    }

    @Test
    public void targetsCompileConstraintsBySourceSetWithoutLoadingUnrequestedLibraries() throws IOException {
        Path first = install("support", "1");
        Path second = install("support", "2");
        Path last = install("support", "9");
        install("ignored", "1");
        Files.writeString(root.resolve("settings.gradle.kts"), "include(\"app\", \"ordinary\", \"test-bom\", \"main-bom\")");
        child("main-bom", """
                plugins { `java-platform` }
                dependencies { constraints { api("lib:support:1"); api("lib:ignored:1") } }
                """);
        child("test-bom", """
                plugins { id("java-platform") }
                dependencies { constraints { api("lib:support:2") } }
                """);
        Path app = child("app", """
                dependencies {
                    implementation(platform(project(":main-bom")))
                    testImplementation(enforcedPlatform(projects.testBom))
                    implementation("lib:support")
                }
                """);
        Path ordinary = child("ordinary", "dependencies { implementation(\"lib:support\") }");
        ModuleClasspath scopes = resolver.resolve(root).modules();
        assertThat(main(scopes, app).jars()).containsExactly(first);
        assertThat(test(scopes, app).jars()).containsExactly(second);
        assertThat(main(scopes, app).estimated()).isEmpty();
        assertThat(test(scopes, app).estimated()).isEmpty();
        assertThat(main(scopes, ordinary).jars()).containsExactly(last);
        assertThat(main(scopes, ordinary).estimated()).containsExactly(last);
    }

    @Test
    public void recognizesAPrivateConfigurationOnlyWhenItIsConnectedToCompileClasspath() throws IOException {
        Path chosen = install("contract", "3");
        Path direct = install("contract", "8");
        Files.writeString(root.resolve("settings.gradle"), "include 'client', 'unrelated', 'platform', 'other'");
        Files.writeString(root.resolve("build.gradle"), """
                configure(allprojects - project(':other')) {
                    configurations {
                        matching { it.name.endsWith("Classpath") }.all { it.extendsFrom(companyVersions) }
                    }
                    dependencies { companyVersions(enforcedPlatform(dependencies.project(path: ":platform"))) }
                }
                """);
        child("platform", """
                plugins { id 'java-platform' }
                dependencies { constraints { api('lib:contract:3') } }
                """);
        Path client = child("client", "dependencies { implementation('lib:contract:8') }");
        Path other = child("other", """
                dependencies {
                    companyVersions(enforcedPlatform(project(':platform')))
                    implementation('lib:contract:8')
                }
                """);
        ModuleClasspath scopes = resolver.resolve(root).modules();
        assertThat(main(scopes, client).jars()).containsExactly(chosen);
        assertThat(test(scopes, client).jars()).containsExactly(chosen);
        assertThat(main(scopes, other).jars()).containsExactly(direct);
    }

    @Test
    public void cyclicPlatformsImportMavenBomsOnceAndKeepConstraintsLocal() throws IOException {
        Path selected = install("managed", "2");
        install("managed", "4");
        Path bom = Files.createDirectories(repository.resolve("lib/bom/7"));
        Files.writeString(bom.resolve("bom-7.pom"), """
                <project>
                    <groupId>lib</groupId><artifactId>bom</artifactId><version>7</version><packaging>pom</packaging>
                    <dependencyManagement><dependencies>
                        <dependency><groupId>lib</groupId><artifactId>managed</artifactId><version>2</version></dependency>
                    </dependencies></dependencyManagement>
                </project>
                """);
        Files.writeString(root.resolve("settings.gradle"), "include 'app', 'alpha', 'beta'");
        child("alpha", """
                plugins { id 'java-platform' }
                dependencies { api(platform(project(':beta'))) }
                """);
        child("beta", """
                plugins { id 'java-platform' }
                dependencies { api(platform(project(':alpha'))); api(platform('lib:bom:7')) }
                """);
        Path app = child("app", """
                dependencies {
                    implementation(platform(project(':alpha')))
                    implementation('lib:managed')
                }
                """);
        ModuleClasspath scopes = resolver.resolve(root).modules();
        assertThat(main(scopes, app).jars()).containsExactly(selected);
        assertThat(main(scopes, app).estimated()).isEmpty();
        assertThat(main(scopes, app).sources()).containsExactly(app);
    }

    @Test
    public void expandsOnlyAppliedScriptsWithinTheBuildAndTerminatesCycles() throws IOException {
        Path base = install("base", "1");
        Path outer = install("extra", "1");
        Path nested = install("nested", "2");
        Path shared = Files.createDirectories(root.resolve("gradle"));
        Files.writeString(root.resolve("settings.gradle"), "include 'lib-core', 'cli'");
        Files.writeString(root.resolve("build.gradle"), """
                ext { libraries = subprojects.findAll { it.name.startsWith("lib-") } }
                configure(libraries) {
                    apply from: "${rootDir}/gradle/base.gradle"
                }
                """);
        Files.writeString(shared.resolve("base.gradle"), """
                dependencies { implementation("lib:base:1") }
                apply from: "$rootDir/gradle/extra.gradle"
                """);
        Files.writeString(shared.resolve("extra.gradle"), """
                apply from: "$rootDir/gradle/base.gradle"
                dependencies { implementation("lib:extra:1") }
                """);
        Path core = child("lib-core", "apply(from = \"local.gradle.kts\")");
        Files.writeString(core.resolve("local.gradle.kts"), "dependencies { testImplementation(\"lib:nested:2\") }");
        Files.writeString(folder.resolve("outside.gradle"), "dependencies { implementation('lib:external:1') }");
        Path tools = child("cli", """
                apply from: "${rootDir}/../outside.gradle"
                // apply from: "${rootDir}/gradle/base.gradle"
                apply from: runtimeFile
                """);
        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        assertThat(resolved.missing()).isEmpty();
        assertThat(main(resolved.modules(), tools).jars()).isEmpty();
        assertThat(main(resolved.modules(), core).jars()).containsExactlyInAnyOrder(base, outer);
        assertThat(test(resolved.modules(), core).jars()).containsExactlyInAnyOrder(base, outer, nested);
    }

    @Test
    public void customCompileConfigurationsAreTransitiveAndScoped() throws IOException {
        Path internal = install("internal", "1");
        Path support = install("support", "2");
        Path exported = install("exported", "3");
        Files.writeString(root.resolve("settings.gradle"), "include 'lib', 'app', 'bridge'");
        Path bridge = child("bridge", "plugins { java }");
        Path lib = child("lib", """
                configurations {
                    compileClasspath.extendsFrom(extra)
                    extra.extendsFrom(secondary)
                    secondary.extendsFrom(extra)
                    testCompileClasspath.extendsFrom(testSupport)
                    runtimeClasspath.extendsFrom(late)
                    api.extendsFrom(external)
                }
                dependencies {
                    extra(project(":bridge"))
                    secondary("lib:internal:1")
                    testSupport("lib:support:2")
                    late("lib:late:1")
                    external("lib:exported:3")
                }
                """);
        Path app = child("app", "dependencies { implementation(project(\":lib\")) }");
        MavenClasspathResolver.Resolved resolved = resolver.resolve(root);
        assertThat(resolved.missing()).isEmpty();
        ModuleClasspath scopes = resolved.modules();
        assertThat(main(scopes, lib).sources()).contains(bridge);
        assertThat(main(scopes, lib).jars()).containsExactlyInAnyOrder(internal, exported);
        assertThat(test(scopes, lib).jars()).contains(support);
        assertThat(main(scopes, app).sources()).doesNotContain(bridge);
        assertThat(main(scopes, app).jars()).containsExactly(exported);
    }

    @Test
    public void aBuildPluginCanAddANonExportedCompileConfigurationToAllSourceSets() throws IOException {
        Path compile = install("needed", "1");
        Files.writeString(root.resolve("settings.gradle"), "include 'adapter', 'gateway', 'unused', 'consumer'");
        Path buildSrc = Files.createDirectories(root.resolve("buildSrc"));
        Files.writeString(buildSrc.resolve("build.gradle"), """
                gradlePlugin {
                    plugins {
                        helpers {
                            id = "build.extras"
                            implementationClass = "project.Extras"
                        }
                    }
                }
                """);
        Path java = Files.createDirectories(buildSrc.resolve("src/main/java/project"));
        Files.writeString(java.resolve("Extras.java"), """
                package project;
                import org.gradle.api.*;
                public class Extras implements Plugin<Project> {
                    public static final String FEATURE = "helpers";
                    public void apply(Project project) {
                        Configuration bucket = project.getConfigurations().create(FEATURE);
                        Configuration late = project.getConfigurations().create("more");
                        SourceSetContainer sets = project.getExtensions().getByType(JavaPluginExtension.class).getSourceSets();
                        sets.all(set -> {
                            project.getConfigurations().getByName(set.getCompileClasspathConfigurationName())
                                    .extendsFrom(bucket);
                            project.getConfigurations().getByName(set.getRuntimeClasspathConfigurationName())
                                    .extendsFrom(late);
                        });
                    }
                    public void unused(Project project) {
                        throw new AssertionError("This plugin must never execute");
                    }
                }
                """);
        Path shared = Files.createDirectories(root.resolve("gradle"));
        Files.writeString(shared.resolve("library.gradle"), "apply plugin: 'build.extras'");
        Path gateway = child("gateway", "plugins { java }");
        String entries = """
                dependencies {
                    helpers(project(":gateway"))
                    helpers("lib:needed:1")
                    more("lib:runtime:2")
                }
                """;
        Path adapter = child("adapter", "apply from: \"$rootDir/gradle/library.gradle\"\n" + entries);
        Path unused = child("unused", "plugins { id(\"build.extras\") apply false }\n" + entries);
        Path consumer = child("consumer", "dependencies { implementation(project(\":adapter\")) }");
        MavenClasspathResolver.Resolved result = resolver.resolve(root);
        assertThat(result.missing()).isEmpty();
        ModuleClasspath scopes = result.modules();
        assertThat(main(scopes, adapter).sources()).contains(gateway);
        assertThat(test(scopes, adapter).sources()).contains(gateway);
        assertThat(main(scopes, adapter).jars()).containsExactly(compile);
        assertThat(main(scopes, unused).jars()).isEmpty();
        assertThat(main(scopes, unused).sources()).doesNotContain(gateway);
        assertThat(main(scopes, consumer).sources()).contains(adapter).doesNotContain(gateway);
        assertThat(main(scopes, consumer).jars()).isEmpty();
    }
}
