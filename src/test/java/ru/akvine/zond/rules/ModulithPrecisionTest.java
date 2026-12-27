package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ModulithCycleRule;
import ru.akvine.zond.rules.logical.ModulithForbiddenDependencyRule;
import ru.akvine.zond.rules.logical.ModulithInternalReferenceRule;
import ru.akvine.zond.rules.logical.ModulithNestedReferenceRule;
import ru.akvine.zond.rules.logical.ModulithUnknownDependencyRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ModulithPrecisionTest {
    private static final String APP = """
            @@src/main/java/shop/Shop.java
            package shop;
            import org.springframework.modulith.Modulithic;
            @Modulithic public class Shop {}
            """;
    private static final String INTERNAL = """
            @@src/main/java/shop/billing/db/Entry.java
            package shop.billing.db;
            public class Entry {}
            @@src/main/java/shop/orders/Order.java
            package shop.orders;
            public class Order { private shop.billing.db.Entry entry; }
            """;
    private static final String NAMED = """
            @@src/main/java/shop/billing/db/package-info.java
            @org.springframework.modulith.NamedInterface("data")
            package shop.billing.db;
            """;
    private static final String DECLARATION = """
            @@src/main/java/shop/orders/package-info.java
            @org.springframework.modulith.ApplicationModule(allowedDependencies = {%s})
            package shop.orders;
            """;
    private static final String BASE = """
            @@src/main/java/shop/billing/Api.java
            package shop.billing;
            public class Api {}
            """;

    @Test
    public void bootDoesNotImplyClosedModulesAndForeignAnnotationsDoNotEnableThem() {
        ModulithInternalReferenceRule rule = new ModulithInternalReferenceRule();
        String boot = APP.replace("org.springframework.modulith.Modulithic",
                "org.springframework.boot.autoconfigure.SpringBootApplication").replace("@Modulithic", "@SpringBootApplication");
        assertThat(rule.checkContext(sample(boot + INTERNAL))).isEmpty();
        assertThat(rule.checkContext(sample(APP.replace("org.springframework.modulith", "example") + INTERNAL))).isEmpty();
        assertThat(rule.checkContext(sample(boot + INTERNAL + DECLARATION.formatted("\"billing\"")))).hasSize(1);
        assertThat(rule.checkContext(sample(APP + INTERNAL.replace("src/main/java/shop/orders", "src/test/java/shop/orders"))))
                .isEmpty();
    }

    @Test
    public void commonPackageAndOpenModuleArePublicButAClosedSubpackageIsNot() {
        ModulithInternalReferenceRule rule = new ModulithInternalReferenceRule();
        assertThat(rule.checkContext(sample(APP + INTERNAL))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("orders", "billing.db.Entry"));
        assertThat(rule.checkContext(sample(APP + INTERNAL + NAMED))).isEmpty();
        String marker = """
                @@src/main/java/shop/billing/package-info.java
                @org.springframework.modulith.ApplicationModule(type = org.springframework.modulith.ApplicationModule.Type.OPEN)
                package shop.billing;
                """;
        assertThat(rule.checkContext(sample(APP + INTERNAL + marker))).isEmpty();
        assertThat(rule.checkContext(sample(APP + INTERNAL.replace("billing.db", "billing")))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"billing,true", "billing :: data,false", "billing::*,false", "billing::**,false"})
    public void explicitTargetsRespectTheNamedInterface(String contract, boolean blocked) {
        ScanContext context = sample(APP + INTERNAL + NAMED + DECLARATION.formatted("\"" + contract + "\""));
        assertThat(new ModulithForbiddenDependencyRule().checkContext(context)).hasSize(blocked ? 1 : 0);
        assertThat(new ModulithInternalReferenceRule().checkContext(context)).isEmpty();
        assertThat(new ModulithUnknownDependencyRule().checkContext(context)).isEmpty();
    }

    @Test
    public void aSharedModuleMakesItsBaseAvailableButAnEmptyContractOtherwiseClosesAccess() {
        String project = INTERNAL.replace("billing.db", "billing") + DECLARATION.formatted("");
        ModulithForbiddenDependencyRule rule = new ModulithForbiddenDependencyRule();
        assertThat(rule.checkContext(sample(APP + project))).hasSize(1);
        assertThat(rule.checkContext(sample(APP.replace("@Modulithic", "@Modulithic(sharedModules = \"billing\")")
                + project))).isEmpty();
        assertThat(rule.checkContext(sample(APP + project.replace("allowedDependencies = {}", "allowedDependencies = {\"billing :: *\"}")))).hasSize(1);
        assertThat(rule.checkContext(sample(APP + project.replace("allowedDependencies = {}", "allowedDependencies = {UNKNOWN}"))))
                .isEmpty();
    }

    @Test
    public void invalidNamesAreReportedAtTheDeclarationOnlyOnce() {
        String project = APP + INTERNAL + NAMED;
        for (String bad : new String[]{"billing::missing", "unknown"}) {
            ScanContext context = sample(project + DECLARATION.formatted("\"" + bad + "\""));
            assertThat(new ModulithUnknownDependencyRule().checkContext(context)).singleElement().satisfies(issue ->
                    assertThat(issue.file().getFileName().toString()).isEqualTo("package-info.java"));
            assertThat(new ModulithForbiddenDependencyRule().checkContext(context)).isEmpty();
        }
    }

    @Test
    public void namedTypesExposeTransitiveSignatureTypesOnlyWhenPropagated() {
        String marker = """
                @@src/main/java/shop/billing/Gateway.java
                package shop.billing;
                @org.springframework.modulith.NamedInterface("api")
                public interface Gateway {
                    java.util.List<shop.billing.db.Row> load();
                }
                @@src/main/java/shop/billing/db/Row.java
                package shop.billing.db;
                public record Row(Entry entry) {}
                """;
        ModulithInternalReferenceRule rule = new ModulithInternalReferenceRule();
        assertThat(rule.checkContext(sample(APP + INTERNAL + marker))).isEmpty();
        assertThat(rule.checkContext(sample(APP + INTERNAL
                + marker.replace("(\"api\")", "(name = \"api\", propagate = false)")))).hasSize(1);
        assertThat(rule.checkContext(sample(APP + INTERNAL + marker.replace("interface Gateway", "abstract class Gateway")
                .replace("java.util.List", "abstract java.util.List")))).hasSize(1);
    }

    @Test
    public void childAccessIsScopedToItsParentAndSiblings() {
        String child = BASE + """
                @@src/main/java/shop/billing/db/package-info.java
                @org.springframework.modulith.ApplicationModule
                package shop.billing.db;
                """;
        ModulithNestedReferenceRule rule = new ModulithNestedReferenceRule();
        assertThat(rule.checkContext(sample(APP + INTERNAL + child))).hasSize(1);
        assertThat(rule.checkContext(sample(APP + INTERNAL.replace("shop.orders", "shop.billing") + child))).isEmpty();
        String subordinate = INTERNAL.replace("shop.orders", "shop.billing.child")
                + DECLARATION.formatted("").replace("(allowedDependencies = {})", "")
                .replace("shop.orders", "shop.billing.child");
        assertThat(rule.checkContext(sample(APP + subordinate + child))).isEmpty();
        assertThat(new ModulithInternalReferenceRule().checkContext(sample(APP + subordinate + BASE))).isEmpty();
    }

    @Test
    public void aCycleAcrossThreeModuleApisTracksActualCodeAndExcludesOpenModules() {
        String graph = APP + """
                @@src/main/java/shop/a/First.java
                package shop.a;
                public class First { shop.b.Second b; }
                @@src/main/java/shop/b/Second.java
                package shop.b;
                public class Second { shop.c.Third c; }
                @@src/main/java/shop/c/Third.java
                package shop.c;
                public class Third { shop.a.First a; }
                """;
        ModulithCycleRule rule = new ModulithCycleRule();
        assertThat(rule.checkContext(sample(graph))).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("a → b → c → a");
            assertThat(issue.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(rule.checkContext(sample(graph))).singleElement().satisfies(issue ->
                assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(2, 2, 2));
        String opened = graph + """
                @@src/main/java/shop/b/package-info.java
                @org.springframework.modulith.ApplicationModule(type = org.springframework.modulith.ApplicationModule.Type.OPEN)
                package shop.b;
                """;
        assertThat(rule.checkContext(sample(opened))).isEmpty();
    }

    @Test
    public void explicitDetectionDoesNotInventAModuleForAnUndeclaredDirectory() {
        String project = APP + INTERNAL + DECLARATION.formatted("").replace("(allowedDependencies = {})", "")
                + """
                @@src/main/resources/application.properties
                spring.modulith.detection-strategy=explicitly-annotated
                """;
        assertThat(new ModulithInternalReferenceRule().checkContext(sample(project))).isEmpty();
    }

    @Test
    public void anInlinedLiteralIsASourceDependencyButNoRuntimeDependencyOnItsOwner() {
        String graph = APP + """
                @@src/main/java/shop/billing/db/Codes.java
                package shop.billing.db;
                public class Codes { public static final int LIMIT = 9; }
                @@src/main/java/shop/orders/Order.java
                package shop.orders;
                import static shop.billing.db.Codes.LIMIT;
                public class Order { int value = LIMIT; }
                """;
        ModulithInternalReferenceRule rule = new ModulithInternalReferenceRule();
        assertThat(rule.checkContext(sample(graph))).isEmpty();
        assertThat(rule.checkContext(sample(graph.replace("= 9;", "= Integer.parseInt(\"9\");")))).hasSize(1);
    }
}
