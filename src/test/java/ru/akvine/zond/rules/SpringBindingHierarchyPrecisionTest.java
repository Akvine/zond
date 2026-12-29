package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.codesmell.UnusedConfigPropertyRule;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringBindingHierarchyPrecisionTest {
    private static final String PARENT = """
            class Parent {
                private int count;
                public void setCount(int v) { count = v; }
            }
            class Base extends Parent {
                private Duration timeout;
                public void setTimeout(Duration v) { timeout = v; }
            }
            @ConfigurationProperties("shop")
            class Settings extends Base {
                private boolean enabled;
                public void setEnabled(boolean v) { enabled = v; }
            }
            """;

    public static void verify(String type, String key, String valid, String wrongKey) {
        UnusedConfigPropertyRule rule = new UnusedConfigPropertyRule();
        String config = "import java.util.*;\nimport java.time.*;\n" + type
                + "\n@@application.properties\nshop.%s=%s\n";
        assertThat(rule.checkContext(EnterpriseSamples.sample(config.formatted(key, valid)))).isEmpty();
        assertThat(rule.checkContext(EnterpriseSamples.sample(config.formatted(key, "not-a-value"))))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.MAJOR);
                    assertThat(issue.message()).doesNotContain("not-a-value");
                });
        assertThat(rule.checkContext(EnterpriseSamples.sample(config.formatted(wrongKey, valid))))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.errorLevel()).isEqualTo(ErrorLevel.INFO);
                    assertThat(issue.message()).contains(wrongKey);
                });
    }

    @ParameterizedTest
    @CsvSource({"count,3", "timeout,3s", "enabled,true"})
    public void inheritsMembersFromTheWholeHierarchy(String property, String value) {
        verify(PARENT, property, value, property + "s");
    }

    @ParameterizedTest
    @CsvSource({
            "T,client.limit,5,client.lmit",
            "T,client.timeout,5s,client.tmeout",
            "List<T>,client[0].limit,5,client[0].limti",
            "'Map<String,T>',client[blue].timeout,2s,client[blue].timeot",
            "'Map<String,T>',client.[eu.west].timeout,3s,client.[eu.west].timeot"
    })
    public void bindsGenericArgumentsInTheConcreteSubclass(String generic, String path, String value, String typo) {
        String type = """
                record Client(int limit, Duration timeout) {}
                class Base<T> {
                    private %1$s client;
                    public void setClient(%1$s value) { client = value; }
                }
                class Intermediate<U> extends Base<U> {}
                @ConfigurationProperties("shop") class Settings extends Intermediate<Client> {}
                """.formatted(generic);
        verify(type, path, value, typo);
    }

    @Test
    public void doesNotAssumeMissingLibraryMembersAreTypos() {
        String project = """
                @ConfigurationProperties("shop")
                class Settings extends LibraryBase {
                    public void setCount(int value) {}
                }
                @@application.properties
                shop.inherited=unknown
                shop.count=broken
                """;
        assertThat(new UnusedConfigPropertyRule().checkContext(EnterpriseSamples.sample(project)))
                .singleElement().satisfies(issue -> assertThat(issue.line()).isEqualTo(2));
    }

    @Test
    public void resolvesMutableNestedConfigurationThroughItsGetter() {
        String type = """
                class Client {
                    private int limit;
                    public void setLimit(int value) {limit = value;}
                }
                @ConfigurationProperties("shop") class Settings {
                    private final Client delegate = new Client();
                    public Client getClient() { return delegate; }
                }
                """;
        verify(type, "client.limit", "5", "client.lmit");
    }

    @Test
    public void mapKeysAreNotBeanPropertyNames() {
        String type = """
                record Client(int limit, Duration timeout) {}
                @ConfigurationProperties("shop") record Settings(Map<String,Client> workers) {}
                """;
        verify(type, "workers[eu].limit", "3", "workers[eu].limi");
        verify(type, "workers.[eu.west].timeout", "1s", "workers.[eu.west].times");
    }
}
