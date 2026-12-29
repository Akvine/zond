package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class DynamicSettingsPrecisionTest {
    private static final String CONFIG = """
            import java.util.*;
            import org.springframework.core.env.Environment;
            class Config {
                Environment env;
                %s
                public String read(String id, String group, int index, boolean flag) {
                    %s
                    return env.getProperty(%s);
                }
            }
            @@application.properties
            shop.%s=1
            shop.%s=1
            """;

    public record Scenario(String expression, String used, String unused, String statements, String methods) {
        public Scenario(String expression, String used, String unused) {
            this(expression, used, unused, "", "");
        }
    }

    public static Stream<Scenario> keys() {
        return Stream.of(
                new Scenario("\"shop.tenant.\" + id + \".timeout\"",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("String.format(\"shop.tenant.%s.timeout\", id)",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("\"shop.tenant.%s.timeout\".formatted(id)",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("String.format(Locale.ROOT, \"shop.tenant.%s.timeout\", id)",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("String.format(\"shop.tenant.%1$s.timeout\", id)",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("String.join(\".\", \"shop\", \"tenant\", id, \"timeout\")",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("\"shop.tenant.\".concat(id).concat(\".timeout\")",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("new StringBuilder(\"shop.tenant.\").append(id).append(\".timeout\").toString()",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("new StringBuilder().append(\"shop.tenant.\").append(id).append(\".timeout\").toString()",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("new StringBuffer(\"shop.tenant.\").append(id).append(\".timeout\").toString()",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("String.join(\".\", \"shop.tenant\", id, \"timeout\")",
                        "tenant.blue.timeout", "tenant.blue.timeot"),
                new Scenario("\"shop.tenant.\" + id + \".region.\" + group + \".timeout\"",
                        "tenant.blue.region.east.timeout", "tenant.blue.region.east.extra.timeout"),
                new Scenario("\"shop.tenant.%s.region.%s.timeout\".formatted(id, group)",
                        "tenant.blue.region.east.timeout", "tenant.blue.region.east.extra.timeout"),
                new Scenario("String.format(\"shop.tenant.%2$s.region.%1$s.timeout\", group, id)",
                        "tenant.blue.region.east.timeout", "tenant.blue.region.east.extra.timeout"),
                new Scenario("String.join(\".\", \"shop.tenant\", id, \"region\", group, \"timeout\")",
                        "tenant.blue.region.east.timeout", "tenant.blue.region.east.extra.timeout"),
                new Scenario("new StringBuilder(\"shop.tenant.\").append(id).append(\".region.\").append(group).append(\".timeout\").toString()",
                        "tenant.blue.region.east.timeout", "tenant.blue.region.east.extra.timeout"),
                new Scenario("\"shop.tenant.\"+id+\".region.\"+id+\".timeout\"",
                        "tenant.blue.region.blue.timeout", "tenant.blue.region.east.timeout"),
                new Scenario("String.format(\"shop.tenant.%1$s.region.%1$s.timeout\",id)",
                        "tenant.blue.region.blue.timeout", "tenant.blue.region.east.timeout"),
                new Scenario("\"shop.tenant.%s.region.%<s.timeout\".formatted(id)",
                        "tenant.blue.region.blue.timeout", "tenant.blue.region.east.timeout"),
                new Scenario("String.join(\".\", \"shop.tenant\", id, \"region\", id, \"timeout\")",
                        "tenant.blue.region.blue.timeout", "tenant.blue.region.east.timeout"),
                new Scenario("\"shop.tenant.\"+keyPart+\".timeout\"",
                        "tenant.blue.timeout", "tenant.orange.timeout",
                        "String keyPart = \"blue\";",
                        ""),
                new Scenario("String.format(\"shop.tenant.%s.timeout\", keyPart)",
                        "tenant.blue.timeout", "tenant.orange.timeout",
                        "String keyPart = \"blue\";",
                        ""),
                new Scenario("String.join(\".\", \"shop.tenant\", keyPart, \"timeout\")",
                        "tenant.blue.timeout", "tenant.orange.timeout",
                        "String keyPart = \"blue\";",
                        ""),
                new Scenario("built",
                        "tenant.blue.timeout", "tenant.orange.timeout",
                        "String keyPart = \"blue\"; String built = String.format(\"shop.tenant.%s.timeout\", keyPart);",
                        ""),
                new Scenario("complete()",
                        "tenant.blue.timeout", "tenant.orange.timeout",
                        "",
                        "public String complete() { return \"shop.tenant.\" + \"blue\" + \".timeout\"; }"),
                new Scenario("\"shop.server.\" + index + \".port\"",
                        "server.12.port", "server.valid.port"),
                new Scenario("String.format(\"shop.server.%d.port\",index)",
                        "server.12.port", "server.valid.port"),
                new Scenario("\"shop.server.%d.port\".formatted(index)",
                        "server.12.port", "server.valid.port"),
                new Scenario("String.join(\".\", \"shop.server\", Integer.toString(index), \"port\")",
                        "server.12.port", "server.valid.port"),
                new Scenario("\"shop.servers[\" + index + \"].port\"",
                        "servers[12].port", "servers[12].ports"),
                new Scenario("String.format(\"shop.servers[%d].port\",index)",
                        "servers[12].port", "servers[12].ports"),
                new Scenario("\"shop.servers[%d].port\".formatted(index)",
                        "servers[12].port", "servers[12].ports"),
                new Scenario("full",
                        "tenant.blue.timeout", "tenant.blue.timeot",
                        "String start = \"shop.tenant.\"; String full = start + id + \".timeout\";",
                        ""),
                new Scenario("full",
                        "tenant.blue.timeout", "tenant.blue.timeot",
                        "String start = \"shop.tenant.\" + id; String full = start + \".timeout\";",
                        ""),
                new Scenario("full",
                        "tenant.blue.timeout", "tenant.blue.timeot",
                        "String start = \"shop.tenant.%s.timeout\"; String full = String.format(start, id);",
                        ""),
                new Scenario("key(id)",
                        "tenant.blue.timeout", "tenant.blue.timeot",
                        "",
                        "public String key(String tenant){ return \"shop.tenant.\"+tenant+\".timeout\"; }"),
                new Scenario("key(id)",
                        "tenant.blue.timeout", "tenant.blue.timeot",
                        "",
                        "public String key(String tenant){ return String.format(\"shop.tenant.%s.timeout\", tenant); }"),
                new Scenario("key(id)",
                        "tenant.blue.timeout", "tenant.blue.timeot",
                        "",
                        "public String key(String tenant){ String name = \"shop.tenant.\" + tenant; return name+\".timeout\"; }"),
                new Scenario("\"shop.tenant.\" + (flag ? \"blue\":\"red\") + \".timeout\"",
                        "tenant.red.timeout", "tenant.orange.timeout"),
                new Scenario("String.format(\"shop.tenant.%s.timeout\",flag ? \"blue\":\"red\")",
                        "tenant.blue.timeout", "tenant.green.timeout"),
                new Scenario("\"shop.tenant.\" + (true ? \"blue\":\"red\") + \".timeout\"",
                        "tenant.blue.timeout", "tenant.red.timeout"));
    }

    @ParameterizedTest
    @MethodSource("keys")
    public void resolvesOnlyThoseKeysThatTheExpressionCanRead(Scenario item) {
        String project = CONFIG.formatted(item.methods(), item.statements(), item.expression(), item.used(), item.unused());
        assertThat(new UnusedConfigPropertyRule().checkContext(EnterpriseSamples.sample(project)))
                .extracting(Violation::line).containsExactly(2);
    }

    @Test
    public void recursiveHelpersAndUnanchoredPatternsCannotHideAWholeSection() {
        String project = CONFIG.formatted("public String recursive(String id) { return recursive(id); }", "",
                "recursive(id)", "one", "two");
        assertThat(new UnusedConfigPropertyRule().checkContext(EnterpriseSamples.sample(project)))
                .extracting(Violation::line).containsExactly(1, 2);
    }

    @Test
    public void malformedArgumentIndexesAreNotInterpretedAsPatterns() {
        String project = CONFIG.formatted("", "", "String.format(\"shop.%99999999999$s.value\", id)", "one.value", "two.value");
        assertThat(new UnusedConfigPropertyRule().checkContext(EnterpriseSamples.sample(project)))
                .extracting(Violation::line).containsExactly(1, 2);
    }
}
