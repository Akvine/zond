package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.logical.DuplicateServiceUseRule;
import ru.akvine.zond.rules.logical.ForeignModuleServiceUseRule;
import ru.akvine.zond.rules.logical.InvalidServiceFactoryRule;
import ru.akvine.zond.rules.logical.JavaModuleCycleRule;
import ru.akvine.zond.rules.logical.MissingProviderConstructorRule;
import ru.akvine.zond.rules.logical.MissingServiceUseRule;
import ru.akvine.zond.rules.logical.NullServiceProviderRule;
import ru.akvine.zond.rules.logical.SplitJavaModulePackageRule;
import ru.akvine.zond.rules.logical.UnexportedJavaPackageRule;
import ru.akvine.zond.rules.logical.UnreadableJavaModuleRule;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class JavaModulePrecisionTest {
    private static final String DESCRIPTOR = "src/main/java/module-info.java";
    private static final String SERVICE = "src/main/java/orders/Port.java";
    private static final String CLIENT = "src/main/java/orders/Client.java";
    private static final String FACTORY = "src/main/java/orders/Factory.java";
    private static final String PORT = "package orders; public interface Port {}";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void verifiesServiceUseAgainstTheRunningJdk(boolean uses, @TempDir Path root) throws Exception {
        Map<String, String> files = Map.of(
                DESCRIPTOR, "module orders { exports orders; " + (uses ? "uses orders.Port;" : "") + " }",
                SERVICE, PORT,
                CLIENT, """
                        package orders;
                        import java.util.ServiceLoader;
                        public class Client {
                            private static final Class<Port> SERVICE = Port.class;
                            public static void invoke() { ServiceLoader.load(Client.SERVICE); }
                        }
                        """);
        Method run = compileClient(root, files);
        if (uses) {
            run.invoke(null);
        } else {
            assertThatThrownBy(() -> run.invoke(null)).hasRootCauseInstanceOf(ServiceConfigurationError.class);
        }
        assertThat(new MissingServiceUseRule().checkContext(context(files))).hasSize(uses ? 0 : 1);
    }

    @Test
    public void verifiesNullFactoryAgainstTheRunningJdk(@TempDir Path root) throws Exception {
        Map<String, String> files = Map.of(
                DESCRIPTOR, "module orders { exports orders; uses orders.Port; provides orders.Port with orders.Factory; }",
                SERVICE, PORT,
                FACTORY, """
                        package orders;
                        public class Factory {
                            private Factory() {}
                            public static Port provider() { return create(); }
                            private static Port create() { return null; }
                        }
                        """,
                CLIENT, """
                        package orders;
                        import java.util.ServiceLoader;
                        public class Client {
                            public static void invoke() {
                                ServiceLoader.load(Client.class.getModule().getLayer(), Port.class).findFirst();
                            }
                        }
                        """);
        Method run = compileClient(root, files);
        assertThatThrownBy(() -> run.invoke(null)).hasRootCauseInstanceOf(ServiceConfigurationError.class);
        ScanContext context = context(files);
        assertThat(new NullServiceProviderRule().checkContext(context)).hasSize(1);
        assertThat(new MissingProviderConstructorRule().checkContext(context)).isEmpty();
    }

    @Test
    public void recognizesProviderFactoryEvenWithPrivateConstructorAndWildcardImport() {
        String descriptor = "import orders.*; module orders { provides Port with Factory; }";
        String provider = """
                package orders;
                public class Factory {
                    private Factory() {}
                    public static Port provider() { return new Local(); }
                    public static class Local implements Port {}
                }
                """;
        ScanContext context = context(Map.of(DESCRIPTOR, descriptor, SERVICE, PORT, FACTORY, provider));
        assertThat(new MissingProviderConstructorRule().checkContext(context)).isEmpty();
        assertThat(new InvalidServiceFactoryRule().checkContext(context)).isEmpty();
        assertThat(new NullServiceProviderRule().checkContext(context)).isEmpty();
        ScanContext broken = context(Map.of(DESCRIPTOR, descriptor, SERVICE, PORT,
                FACTORY, provider.replace("Port provider()", "Integer provider()").replace("new Local()", "1")));
        assertThat(new InvalidServiceFactoryRule().checkContext(broken)).hasSize(1);
    }

    @Test
    public void resolvesImportedNameInDescriptorButNotUnusedClassWithSameSimpleName() {
        Map<String, String> files = Map.of(
                DESCRIPTOR, "import orders.Port; module orders { uses Port; uses orders.Port; }",
                SERVICE, PORT,
                CLIENT, "package orders; public class Client { public static void main(String[] args) {} }",
                "src/main/java/other/Port.java", "package other; public class Port {}");
        assertThat(new DuplicateServiceUseRule().checkContext(context(files))).hasSize(1);
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files))
                .extracting(issue -> issue.file().getParent().getFileName().toString()).containsExactly("other");
    }

    @Test
    public void exportedApiRemainsReachableWhileUnpublishedMembersAreChecked() {
        Map<String, String> files = Map.of(
                DESCRIPTOR, "module orders { exports orders to client; opens internal; }",
                CLIENT, """
                        package orders;
                        public class Client {
                            public String fetch() { return "ok"; }
                            void orphan() {}
                        }
                        """,
                "src/main/java/internal/Unused.java", "package internal; public class Unused {}",
                "src/main/java/orders/Boot.java", "package orders; public class Boot { public static void main(String[] args) {} }");
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files))
                .extracting(issue -> issue.file().getFileName().toString()).containsExactly("Unused.java");
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .extracting(Violation::message).singleElement().asString().contains("orphan");
    }

    @Test
    public void checksRegistrationOrderAndExplicitReceiver() {
        String code = """
                package orders;
                import java.util.ServiceLoader;
                public class Client {
                    private static final Module OWNER = Client.class.getModule();
                    private static void register() { OWNER.addUses(Port.class); }
                    public static void start() { %s }
                }
                """;
        String load = "ServiceLoader.load(Port.class);";
        String descriptor = "module orders {}";
        MissingServiceUseRule rule = new MissingServiceUseRule();
        assertThat(rule.checkContext(context(Map.of(DESCRIPTOR, descriptor, SERVICE, PORT, CLIENT,
                code.formatted("register();" + load))))).isEmpty();
        assertThat(rule.checkContext(context(Map.of(DESCRIPTOR, descriptor, SERVICE, PORT, CLIENT,
                code.formatted(load + "register();"))))).hasSize(1);
        ScanContext other = context(Map.of(DESCRIPTOR, "module orders { requires payments; }",
                CLIENT, code.formatted("Port.class.getModule().addUses(Port.class);" + load)
                        .replace("import java.util", "import billing.Port; import java.util"),
                "billing/" + DESCRIPTOR, "module payments { exports billing; }",
                "billing/src/main/java/billing/Port.java", "package billing; public interface Port {}"));
        assertThat(new ForeignModuleServiceUseRule().checkContext(other)).hasSize(1);
        assertThat(rule.checkContext(other)).isEmpty();
    }

    @Test
    public void distinguishesReadabilityFromExportsAndDeepReflection() {
        String middle = "module orders.middle { requires %spayments; }";
        String service = "module payments { %s billing; }";
        String client = "package orders; import billing.Port; public class Client { public Port port; }";
        for (boolean transitive : List.of(false, true)) {
            for (boolean exports : List.of(false, true)) {
                ScanContext context = context(Map.of(DESCRIPTOR, "module orders { requires orders.middle; }",
                        "middle/" + DESCRIPTOR, middle.formatted(transitive ? "transitive " : ""),
                        "billing/" + DESCRIPTOR, service.formatted(exports ? "exports" : "opens"),
                        "billing/src/main/java/billing/Port.java", "package billing; public interface Port {}",
                        CLIENT, client));
                assertThat(new UnreadableJavaModuleRule().checkContext(context)).hasSize(transitive ? 0 : 1);
                assertThat(new UnexportedJavaPackageRule().checkContext(context)).hasSize(transitive && !exports ? 1 : 0);
            }
        }
    }

    @Test
    public void transitivePlatformDependencyAndUnresolvedExternalModule() {
        String source = "package orders; public class Client { java.util.logging.Logger log; }";
        for (String dependency : List.of("java.sql", "java.se", "third.party", "java.logging")) {
            ScanContext context = context(Map.of(DESCRIPTOR, "module orders { requires " + dependency + "; }",
                    CLIENT, source));
            assertThat(new UnreadableJavaModuleRule().checkContext(context)).isEmpty();
        }
        ScanContext context = context(Map.of(DESCRIPTOR, "module orders {}", CLIENT, source));
        assertThat(new UnreadableJavaModuleRule().checkContext(context)).hasSize(1);
    }

    @Test
    public void cycleIsReportedOnceAndSplitPackageRequiresTwoVisibleOwners() {
        ScanContext loop = context(Map.of(DESCRIPTOR, "module orders { requires payments; }",
                "b/" + DESCRIPTOR, "module payments { requires static shipping; }",
                "c/" + DESCRIPTOR, "module shipping { requires transitive orders; }"));
        assertThat(new JavaModuleCycleRule().checkContext(loop)).extracting(Violation::message)
                .singleElement().asString().contains("orders", "payments", "shipping");
        for (String target : List.of("orders", "unrelated")) {
            ScanContext split = context(Map.of(DESCRIPTOR, "module orders { requires payments; requires shipping; }",
                    "b/" + DESCRIPTOR, "module payments { exports domain; }",
                    "b/src/main/java/domain/Bill.java", "package domain; public class Bill {}",
                    "c/" + DESCRIPTOR, "module shipping { exports domain to " + target + "; }",
                    "c/src/main/java/domain/Parcel.java", "package domain; public class Parcel {}"));
            assertThat(new SplitJavaModulePackageRule().checkContext(split)).hasSize(target.equals("orders") ? 1 : 0);
        }
    }

    private ScanContext context(Map<String, String> files) {
        List<SourceFile> sources = RuleTests.project(files);
        return new ScanContext(Path.of("."), sources, List.of(), List.of());
    }

    private Method compileClient(Path root, Map<String, String> sources) throws Exception {
        Path output = Files.createDirectories(root.resolve("classes"));
        List<String> options = new ArrayList<>(List.of("-proc:none", "-d", output.toString()));
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = root.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue());
            options.add(file.toString());
        }
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, errors, options.toArray(String[]::new));
        assertThat(result).as(errors.toString()).isZero();
        ModuleFinder finder = ModuleFinder.of(output);
        Configuration configuration = ModuleLayer.boot().configuration()
                .resolve(finder, ModuleFinder.of(), Set.of("orders"));
        ModuleLayer layer = ModuleLayer.boot().defineModulesWithOneLoader(configuration,
                ClassLoader.getPlatformClassLoader());
        return layer.findLoader("orders").loadClass("orders.Client").getMethod("invoke");
    }

    @Test
    public void reportsOneMissingRequirementOnEditableDescriptorForGeneratedClients() {
        ScanContext context = context(Map.of(DESCRIPTOR, "module orders {}",
                CLIENT, """
                        package orders;
                        @javax.annotation.processing.Generated("mapper") public class Client {}
                        """,
                FACTORY, """
                        package orders;
                        @javax.annotation.processing.Generated("proxy") public class Factory {}
                        """));
        assertThat(new UnreadableJavaModuleRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.file()).isEqualTo(Path.of(DESCRIPTOR));
            assertThat(issue.message()).contains("requires java.compiler", ".java:2");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"build.gradle", "build.gradle.kts", "pom.xml"})
    public void checksCompilerArgumentsOfProductionTaskOnly(String buildFile) {
        String both = switch (buildFile) {
            case "pom.xml" -> """
                    <project><build><plugins><plugin><artifactId>maven-compiler-plugin</artifactId>
                    <configuration><compilerArgs>
                    <arg>--add-reads</arg><arg>orders=payments</arg>
                    <arg>--add-exports=payments/billing=client,orders</arg>
                    </compilerArgs></configuration></plugin></plugins></build></project>
                    """;
            case "build.gradle.kts" -> """
                    tasks.named<JavaCompile>("compileJava") {
                        options.compilerArgs.addAll(listOf("--add-reads=orders=payments", "--add-exports=payments/billing=orders"))
                    }
                    """;
            default -> """
                    compileJava {
                        options.compilerArgs += ['--add-reads', 'orders=payments', '--add-exports', 'payments/billing=orders']
                    }
                    """;
        };
        Map<String, String> files = Map.of(DESCRIPTOR, "module orders {}",
                CLIENT, "package orders; import billing.Port; public class Client { public Port port; }",
                "billing/" + DESCRIPTOR, "module payments { opens billing; }",
                "billing/src/main/java/billing/Port.java", "package billing; public interface Port {}");
        ScanContext enabled = configured(files, buildFile, both);
        assertThat(new UnreadableJavaModuleRule().checkContext(enabled)).isEmpty();
        assertThat(new UnexportedJavaPackageRule().checkContext(enabled)).isEmpty();
        ScanContext open = configured(files, buildFile, both.replace("--add-exports", "--add-opens"));
        assertThat(new UnexportedJavaPackageRule().checkContext(open)).hasSize(1);
        ScanContext unrelated = configured(files, buildFile,
                both.replace("compileJava", "compileTestJava").replace("maven-compiler", "maven-jar"));
        assertThat(new UnreadableJavaModuleRule().checkContext(unrelated)).hasSize(1);
    }

    private ScanContext configured(Map<String, String> files, String filename, String contents) {
        TextFileType type = filename.endsWith("xml") ? TextFileType.POM : TextFileType.GRADLE;
        TextFile build = new TextFile(Path.of(filename), contents.lines().toList(), type);
        return new ScanContext(Path.of("."), RuleTests.project(files), List.of(), List.of(build));
    }
}
