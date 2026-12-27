package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.PackageCycleRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PackageReferencePrecisionTest {
    @Test
    public void ignoresImportsUsedOnlyInDocumentationCommentsAndStrings() {
        String client = """
                package app.client;
                import app.server.Server;
                /** @see Server */
                class Client {
                    // Server old;
                    String name = "Server";
                }
                """;
        String server = "package app.server; import app.client.Client; class Server { Client current; }";
        assertThat(scan(client, server)).isEmpty();
        assertThat(scan(client.replace("String name", "Server live; String name"), server)).singleElement()
                .satisfies(item -> assertThat(item.message()).contains("Server.java", "строка 1"));
        assertThat(scan("package app.client; import app.server.Server; class Client {}",
                "package app.server; import app.client.Client; class Server {}")).isEmpty();
    }

    @Test
    public void honorsAnnotationAndStaticMemberUses() {
        String client = "package app.client; import app.server.Server; @Server class Client { static int read(){return 1;} }";
        String server = "package app.server; import static app.client.Client.read; @interface Server { int n = read(); }";
        assertThat(scan(client, server)).hasSize(1);
        assertThat(scan(client, server.replace("= read()", "= 1"))).isEmpty();
    }

    @Test
    public void aWildcardNeedsAReferencedTypeInThePackage() {
        String client = "package app.client; import app.server.*; class Client { Server current; }";
        String server = "package app.server; import app.client.Client; class Server { Client current; }";
        assertThat(scan(client, server)).hasSize(1);
        assertThat(scan(client.replace("Server current;", "Object current;"), server)).isEmpty();
    }

    @Test
    public void staticStarImportOnlyMattersWhenAnExternalMemberIsRead() {
        String client = "package app.client; import static app.server.Server.*; class Client { %s }";
        String server = "package app.server; import app.client.Client; class Server {"
                + "Client current; static int read() { return 1; } static final int SIZE = 1; }";
        assertThat(scan(client.formatted("int value = 2;"), server)).isEmpty();
        assertThat(scan(client.formatted("int value = read();"), server)).hasSize(1);
        assertThat(scan(client.formatted("int read() { return 0; } int value = read();"), server)).isEmpty();
        assertThat(scan(client.formatted("int value = SIZE;"), server)).hasSize(1);
    }

    @Test
    public void fullNamesAndTypesInsideGenericsDoNotNeedAnImport() {
        String client = "package app.client; class Client { java.util.List<app.server.Server> entries; }";
        String server = "package app.server; class Server { app.client.Client current; }";
        assertThat(scan(client, server)).hasSize(1);
        assertThat(scan(client.replace("app.server.Server", "other.server.Server"), server)).isEmpty();
    }

    @Test
    public void aShadowedReceiverIsNotAStaticDependency() {
        String client = "package app.client; import app.server.Server; class Client {"
                + "int x(String Server) { return Server.length(); } }";
        String server = "package app.server; import app.client.Client; class Server { Client current; }";
        assertThat(scan(client, server)).isEmpty();
    }

    @Test
    public void reportsOneClosedPathAndExplainsOnlyWhenEnabled() {
        Map<String, String> files = Map.of(
                "a/A.java", "package org.a; public class A { org.b.B link; }",
                "b/B.java", "package org.b; public class B { org.c.C link; }",
                "c/C.java", "package org.c; public class C { org.a.A link; }");
        PackageCycleRule rule = new PackageCycleRule();
        assertThat(RuleTests.checkProject(rule, files)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("org.a → org.b → org.c → org.a");
            assertThat(issue.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.checkProject(rule, files)).singleElement().satisfies(issue ->
                assertThat(issue.steps()).extracting(Violation.Step::action)
                        .containsExactly("org.a → org.b", "org.b → org.c", "org.c → org.a"));
    }

    private List<Violation> scan(String client, String server) {
        return RuleTests.checkProject(new PackageCycleRule(), Map.of(
                "app/client/Client.java", client,
                "app/server/Server.java", server));
    }
}
