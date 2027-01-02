package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ResourceOriginPrecisionTest {
    private final HttpCallInLoopRule rule = new HttpCallInLoopRule(21);

    @ParameterizedTest
    @ValueSource(strings = {"loader.getResources(name)", "ClassLoader.getSystemResources(name)",
            "loader == null ? ClassLoader.getSystemResources(name) : loader.getResources(name)"})
    public void followsClassLoaderEnumerationWithoutClassifyingAllEnumerationsAsLocal(String expression) {
        String source = """
                import java.net.*;
                import java.util.*;
                class Catalog {
                    public void load(ClassLoader loader, String name, Enumeration<URL> dynamic) throws Exception {
                        Enumeration<URL> items = %s;
                        while (items.hasMoreElements()) {
                            URL current = items.nextElement();
                            current.openConnection().getInputStream().close();
                        }
                        for (URL url : Collections.list(items)) { url.openStream().close(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source.formatted(expression))).isEmpty();
        assertThat(RuleTests.lines(rule, source.formatted("dynamic"))).containsExactlyInAnyOrder(8, 10);
    }

    @Test
    public void springResourcesRetainTheSchemeAcrossTheReceiverAndNestedHelper() {
        String code = """
                import org.springframework.core.io.*;
                import java.net.*;
                import java.util.*;
                class Catalog {
                    ResourceLoader loader;
                    public void read(List<String> ids) throws Exception {
                        for (String id : ids) {
                            String path = %s + id;
                            Resource resource = loader.getResource(path);
                            fetch(resource);
                        }
                    }
                    private static void fetch(Resource r) throws Exception {
                        URL url = r.getURL();
                        url.openStream().close();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code.formatted("ResourceLoader.CLASSPATH_URL_PREFIX"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("\"classpath:/classes/\""))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("\"jar:https://example.invalid/x.jar!/\""))).containsExactly(10);
        assertThat(RuleTests.lines(rule, code.formatted("\"https://example.invalid/\""))).containsExactly(10);
    }

    @Test
    public void delegatedResourceRetainsTheAddressAndUnknownTransportRemainsConditional() {
        String source = """
                package org.springframework.core.io;
                import java.net.*;
                interface Resource { boolean exists() throws Exception; }
                interface ResourceLoader { Resource getResource(String url); }
                class Remote implements Resource {
                    URL location;
                    public boolean exists() throws Exception { return location.openStream().read() >= 0; }
                }
                class Delegating implements Resource {
                    Resource delegate;
                    public boolean exists() throws Exception { return delegate.exists(); }
                }
                class Reader {
                    ResourceLoader loader;
                    public boolean check(String name) throws Exception {
                        Resource item = loader.getResource(%s + name);
                        return item.exists();
                    }
                    public void load(String[] names) throws Exception {
                        for (String name : names) { check(name); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source.formatted("\"classpath:/x/\""))).isEmpty();
        assertThat(RuleTests.check(rule, source.formatted("\"https://example.invalid/\""))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).doesNotContain("Адрес Spring Resource не определён"));
        assertThat(RuleTests.check(rule, source.formatted("\"\""))).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("Адрес Spring Resource не определён");
            assertThat(issue.confidence()).isEqualTo(ru.akvine.zond.enums.Confidence.SUSPICION);
        });
    }

    @Test
    public void classpathPatternsAndNestedRemoteJarsHaveDistinctCosts() {
        String source = """
                package org.springframework.core.io.support;
                import java.net.*;
                interface ResourcePatternResolver { String CLASSPATH_ALL_URL_PREFIX = "classpath*:"; }
                class Index {
                    URL location;
                    public void getResources(String pattern) throws Exception {
                        location.openConnection().getInputStream().close();
                    }
                    public void load(String[] names) throws Exception {
                        for (String name : names) { getResources(%s + name); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source.formatted("ResourcePatternResolver.CLASSPATH_ALL_URL_PREFIX"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.formatted("\"jar:https://example.invalid/x.jar!/\""))).hasSize(1);
    }
}
