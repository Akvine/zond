package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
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

    private List<Violation> scan(String client, String server) {
        return RuleTests.checkProject(new PackageCycleRule(), Map.of(
                "app/client/Client.java", client,
                "app/server/Server.java", server));
    }
}
