package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.rules.codesmell.DuplicateDependencyRule;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.MavenPoms;
import ru.akvine.zond.rules.logical.CircularMavenPropertyRule;
import ru.akvine.zond.rules.logical.DuplicateMavenExecutionRule;
import ru.akvine.zond.rules.logical.DuplicateMavenPluginRule;
import ru.akvine.zond.rules.logical.DuplicateMavenProfileRule;
import ru.akvine.zond.rules.logical.InvalidMavenDependencyScopeRule;
import ru.akvine.zond.rules.logical.InvalidMavenModuleRule;
import ru.akvine.zond.rules.logical.InvalidMavenOptionalRule;
import ru.akvine.zond.rules.logical.InvalidMavenRepositoryRule;
import ru.akvine.zond.rules.logical.InvalidMavenSystemPathRule;
import ru.akvine.zond.rules.logical.MavenAggregatorPackagingRule;
import ru.akvine.zond.rules.logical.MavenCoordinatesRule;
import ru.akvine.zond.rules.logical.MavenDependencyVersionMissingRule;
import ru.akvine.zond.rules.logical.MavenModelVersionRule;
import ru.akvine.zond.rules.logical.MavenParentMismatchRule;
import ru.akvine.zond.rules.logical.MavenSelfDependencyRule;
import ru.akvine.zond.rules.logical.MavenUnpinnedPluginRule;
import ru.akvine.zond.rules.logical.NonPomMavenImportRule;
import ru.akvine.zond.rules.logical.UnstableDependencyVersionRule;
import ru.akvine.zond.rules.resources.GracefulShutdownMissingRule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class MavenModelsPrecisionTest {
    private static final String POM = """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>store</groupId><artifactId>orders</artifactId><version>2.0</version>
              %s
            </project>
            """;
    private static final String LIBRARY = """
            <dependency>
              <groupId>example</groupId><artifactId>core</artifactId>%s
            </dependency>
            """;
    private static final String PARENT = """
            @@pom.xml
            <project><modelVersion>4.0.0</modelVersion>
              <groupId>platform</groupId><artifactId>parent</artifactId><version>1.0</version>
              <packaging>pom</packaging>
              <properties><rev>3.0-SNAPSHOT</rev></properties>
            </project>
            """;
    private static final String CHILD = """
            @@app/pom.xml
            <project><modelVersion>4.0.0</modelVersion>
              <parent><groupId>platform</groupId><artifactId>parent</artifactId><version>1.0</version></parent>
              <artifactId>app</artifactId>
              <dependencies>
                <dependency><groupId>libs</groupId><artifactId>common</artifactId><version>${rev}</version></dependency>
              </dependencies>
            </project>
            """;

    @Test
    public void indexUsesOnlyTheDeclaredParentAndIsIsolatedFromOtherScans() {
        ScanContext context = sample(PARENT + CHILD);
        TextFile child = context.textFiles().getLast();
        List<BuildFiles.Dependency> result = BuildFiles.dependencies(child, context);
        assertThat(result).extracting(BuildFiles.Dependency::version).containsExactly("3.0-SNAPSHOT");
        ScanContext module = context.forModule(List.of(), List.of(), List.of(child));
        assertThat(BuildFiles.dependencies(child, module)).isSameAs(result);
        assertThat(MavenPoms.of(context).root(child).orElseThrow())
                .isSameAs(MavenPoms.of(module).model(child).orElseThrow().root());
        ScanContext second = sample(PARENT.replace("3.0-SNAPSHOT", "4.0") + CHILD);
        assertThat(BuildFiles.dependencies(second.textFiles().getLast(), second))
                .extracting(BuildFiles.Dependency::version).containsExactly("4.0");
        ScanContext other = sample(PARENT + CHILD.replace("platform", "unrelated"));
        assertThat(new UnstableDependencyVersionRule().checkContext(other)).isEmpty();
        assertThat(new MavenParentMismatchRule().checkContext(other)).extracting(Violation::line).containsExactly(2);
        ScanContext anotherVersion = sample(PARENT + CHILD.replace("1.0", "1.1"));
        assertThat(new UnstableDependencyVersionRule().checkContext(anotherVersion)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "org.example:base", "absent/pom.xml"})
    public void externalOrUnknownParentDoesNotSupplyLocalProperties(String path) {
        ScanContext context = sample(PARENT + CHILD.replace("</parent>",
                "<relativePath>" + path + "</relativePath></parent>"));
        assertThat(new UnstableDependencyVersionRule().checkContext(context)).isEmpty();
        assertThat(new MavenParentMismatchRule().checkContext(context)).isEmpty();
    }

    @Test
    public void defaultProfileOverridesTheVersionButSeparateProfilesDoNotCollide() {
        String project = """
                <properties><rev>1.0-SNAPSHOT</rev></properties>
                <dependencies>
                  <dependency><groupId>libs</groupId><artifactId>base</artifactId><version>${rev}</version></dependency>
                </dependencies>
                <profiles>
                  <profile>
                    <id>default</id>
                    <activation><activeByDefault>true</activeByDefault></activation>
                    <properties><rev>1.0</rev></properties>
                  </profile>
                  <profile>
                    <id>test</id>
                    <properties><rev>2.0</rev></properties>
                    <dependencies>
                      <dependency><groupId>libs</groupId><artifactId>base</artifactId><version>${rev}</version></dependency>
                    </dependencies>
                  </profile>
                </profiles>
                """;
        ScanContext context = pom(project);
        assertThat(new UnstableDependencyVersionRule().checkContext(context)).isEmpty();
        assertThat(new DuplicateDependencyRule().checkContext(context)).isEmpty();
        assertThat(BuildFiles.dependencies(context.textFiles().getFirst(), context))
                .extracting(BuildFiles.Dependency::version).containsExactly("1.0", "2.0");
        assertThat(new UnstableDependencyVersionRule().checkContext(
                pom(project.replace("<rev>2.0</rev>", "<rev>2.0-SNAPSHOT</rev>")))).hasSize(1);
    }

    @Test
    public void classifierTypeManagementAndPluginDependenciesHaveDifferentScopes() {
        String direct = dependencies(LIBRARY.formatted(""));
        String managed = LIBRARY.formatted("<version>1.0</version>");
        String test = managed.replace("<version>", "<classifier>tests</classifier><version>");
        String plugin = "<build><plugins><plugin><artifactId>tool</artifactId>"
                + dependencies(managed) + "</plugin></plugins></build>";
        ScanContext context = pom(direct + management(managed + test) + plugin);
        assertThat(new DuplicateDependencyRule().checkContext(context)).isEmpty();
        assertThat(new MavenDependencyVersionMissingRule().checkContext(context)).isEmpty();
        assertThat(new MavenDependencyVersionMissingRule().checkContext(pom(direct + management(test) + plugin)))
                .hasSize(1);
        assertThat(new DuplicateDependencyRule().checkContext(pom(direct + management(managed + managed))))
                .hasSize(1);
        String bom = LIBRARY.formatted("<version>1</version><scope>import</scope><type>pom</type>")
                .replace("core", "parent-bom");
        assertThat(new MavenDependencyVersionMissingRule().checkContext(pom(direct + management(bom)))).isEmpty();
        assertThat(new NonPomMavenImportRule().checkContext(pom(management(bom)))).isEmpty();
        assertThat(new NonPomMavenImportRule().checkContext(pom(management(bom.replace(">pom<", ">jar<")))))
                .hasSize(1);
        assertThat(new InvalidMavenDependencyScopeRule().checkContext(pom(dependencies(bom)))).hasSize(1);
    }

    @Test
    public void rejectsWrongPathsAndBooleanValuesWithoutAssumingLocalFileAvailability() {
        String system = "<version>1</version><scope>system</scope><systemPath>%s</systemPath>";
        InvalidMavenSystemPathRule paths = new InvalidMavenSystemPathRule();
        for (String absolute : List.of("C:/sdk/lib.jar", "/usr/lib/tool.jar", "${project.basedir}/lib.jar")) {
            assertThat(paths.checkContext(pom(dependencies(LIBRARY.formatted(system.formatted(absolute)))))).isEmpty();
        }
        assertThat(paths.checkContext(pom(dependencies(LIBRARY.formatted(system.formatted("lib/test.jar"))))))
                .hasSize(1);
        String optional = "<version>1</version><optional>yes</optional>";
        InvalidMavenOptionalRule flags = new InvalidMavenOptionalRule();
        assertThat(flags.checkContext(pom(dependencies(LIBRARY.formatted(optional))))).hasSize(1);
        assertThat(flags.checkContext(pom(dependencies(LIBRARY.formatted(optional.replace("yes", "True"))))))
                .isEmpty();
        assertThat(flags.checkContext(pom(dependencies(LIBRARY.formatted(optional.replace("yes", "${flag}"))))))
                .isEmpty();
    }

    @Test
    public void systemPathIsForbiddenUnderOtherScopesEvenWhenBasedirIsDynamic() {
        InvalidMavenSystemPathRule rule = new InvalidMavenSystemPathRule();
        String path = "<version>1</version><systemPath>${project.basedir}/lib.jar</systemPath>";
        for (String scope : List.of("", "<scope>compile</scope>", "<scope>import</scope>")) {
            assertThat(rule.checkContext(pom(dependencies(LIBRARY.formatted(scope + path))))).hasSize(1);
        }
        assertThat(rule.checkContext(pom(dependencies(LIBRARY.formatted("<scope>${scope}</scope>" + path)))))
                .isEmpty();
    }

    @Test
    public void pluginScopeAndImplicitIdsRespectTheMavenModel() {
        String execution = "<executions><execution/><execution><id>default</id></execution></executions>";
        String plugin = "<plugin><artifactId>example</artifactId>" + execution + "</plugin>";
        String plugins = "<plugins>" + plugin + "</plugins>";
        ScanContext context = pom("<build>" + plugins + "</build>");
        assertThat(new DuplicateMavenExecutionRule().checkContext(context)).hasSize(1);
        assertThat(new DuplicateMavenPluginRule().checkContext(context)).isEmpty();
        String qualified = plugin.replace("<artifactId>", "<groupId>org.apache.maven.plugins</groupId><artifactId>");
        ScanContext duplicate = pom("<build><plugins>" + plugin + qualified + "</plugins></build>");
        assertThat(new DuplicateMavenPluginRule().checkContext(duplicate)).hasSize(1);
        String direct = "<plugin><groupId>example</groupId><artifactId>helper</artifactId></plugin>";
        String declaration = "<plugins>" + direct + "</plugins>";
        String managed = "<pluginManagement>" + declaration.replace("</plugin>", "<version>2</version></plugin>")
                + "</pluginManagement>";
        ScanContext pinned = pom("<build>" + managed + declaration + "</build>");
        assertThat(new DuplicateMavenPluginRule().checkContext(pinned)).isEmpty();
        assertThat(new MavenUnpinnedPluginRule().checkContext(pinned)).isEmpty();
        assertThat(new MavenUnpinnedPluginRule().checkContext(pom("<build>" + declaration + "</build>"))).hasSize(1);
    }

    @Test
    public void distinguishesModelAndProjectCoordinatesFromVariables() {
        ScanContext malformed = sample("@@pom.xml\n" + POM.formatted("").replace("orders", "bad$")
                .replace("4.0.0", "test$"));
        assertThat(new MavenModelVersionRule().checkContext(malformed)).hasSize(1);
        assertThat(new MavenCoordinatesRule().checkContext(malformed)).hasSize(1);
        assertThat(new MavenCoordinatesRule().checkContext(sample(PARENT + CHILD))).isEmpty();
        ScanContext unknown = pom(dependencies(LIBRARY.formatted("<version>1</version>")
                .replace("example", "${external.group}")));
        assertThat(new MavenCoordinatesRule().checkContext(unknown)).isEmpty();
        String self = "<dependency><groupId>${project.groupId}</groupId><artifactId>${project.artifactId}</artifactId>"
                + "<version>${project.version}</version></dependency>";
        MavenSelfDependencyRule rule = new MavenSelfDependencyRule();
        assertThat(rule.checkContext(pom(dependencies(self)))).hasSize(1);
        assertThat(rule.checkContext(pom(dependencies(self.replace("${project.version}", "1.0"))))).isEmpty();
        assertThat(rule.checkContext(pom(dependencies(self.replace("</dependency>",
                "<classifier>tests</classifier></dependency>"))))).isEmpty();
    }

    @Test
    public void validatesSeparateNamespacesOfModulesProfilesAndRepositories() {
        String repo = "<id>releases</id><url>file:///local</url>";
        String plugin = "<pluginRepositories><pluginRepository>" + repo + "</pluginRepository></pluginRepositories>";
        String regular = "<repositories><repository>" + repo + "</repository></repositories>";
        InvalidMavenRepositoryRule repository = new InvalidMavenRepositoryRule();
        assertThat(repository.checkContext(pom(plugin + regular))).isEmpty();
        assertThat(repository.checkContext(pom(regular.replace("releases", "local")))).hasSize(1);
        assertThat(repository.checkContext(pom(regular.replace("<url>file:///local</url>", "")))).hasSize(1);
        ScanContext modules = pom("<modules><module>app</module><module>app</module></modules>");
        assertThat(new InvalidMavenModuleRule().checkContext(modules)).hasSize(1);
        assertThat(new MavenAggregatorPackagingRule().checkContext(modules)).hasSize(1);
        String defaults = "<profiles><profile/><profile><id>default</id></profile></profiles>";
        assertThat(new DuplicateMavenProfileRule().checkContext(pom(defaults))).hasSize(1);
    }

    @Test
    public void guardsPropertyExpansionAndLongChainsWithoutStackGrowth() {
        Map<String, String> chain = new HashMap<>();
        for (int i = 0; i < 10_000; i++) {
            chain.put("v" + i, "${v" + (i + 1) + "}");
        }
        assertThat(MavenExpressions.cycle(chain)).isEmpty();
        chain.put("v10000", "${v0}");
        assertThat(MavenExpressions.cycle(chain).orElseThrow()).hasSize(10_001);
        assertThat(MavenExpressions.resolve("${v}", Map.of("v", "${v}".repeat(64)))).isEqualTo("${v}");
        String props = "<properties><a>${b}</a><b>${c}</b><c>${a}</c></properties>";
        CircularMavenPropertyRule cycle = new CircularMavenPropertyRule();
        assertThat(cycle.checkContext(pom(props))).hasSize(1);
        assertThat(cycle.checkContext(pom(props.replace("${a}", "3.0")))).isEmpty();
    }

    @Test
    public void gracefulShutdownIsScopedToOnlyTheWebModuleWithAnOlderBootVersion() {
        String project = """
                @@legacy/build.gradle.kts
                plugins { id("org.springframework.boot") version "3.2.5" }
                dependencies { implementation("org.springframework.boot:spring-boot-starter-webflux") }
                @@legacy/src/main/resources/application.properties
                server.port=8083
                @@api/build.gradle
                plugins { id 'org.springframework.boot' version '3.4.3' }
                dependencies { implementation 'org.springframework.boot:spring-boot-starter-web' }
                @@api/src/main/resources/application.properties
                server.shutdown=graceful
                """;
        GracefulShutdownMissingRule rule = new GracefulShutdownMissingRule();
        assertThat(rule.checkContext(sample(project))).singleElement()
                .satisfies(v -> assertThat(v.message()).contains("Spring Boot 3.2"));
        assertThat(rule.checkContext(sample(project.replace("implementation(", "testImplementation(")))).isEmpty();
        assertThat(rule.checkContext(sample(project.replace("server.port=8083",
                "spring.main.web-application-type=none")))).isEmpty();
        assertThat(rule.checkContext(sample(project.replace("3.2.5", "3.4.1")))).isEmpty();
    }

    private ScanContext pom(String body) {
        return sample("@@pom.xml\n" + POM.formatted(body));
    }

    private String dependencies(String contents) {
        return "<dependencies>\n" + contents + "</dependencies>";
    }

    private String management(String contents) {
        return "<dependencyManagement>" + dependencies(contents) + "</dependencyManagement>";
    }
}
