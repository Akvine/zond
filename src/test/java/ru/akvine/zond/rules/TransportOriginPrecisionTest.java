package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

public class TransportOriginPrecisionTest {
    private final HttpCallInLoopRule rule = new HttpCallInLoopRule(21);

    public String code(String url, String use) {
        return """
                import java.net.*;
                import java.nio.file.*;
                import java.util.*;
                class Transport {
                    public void download(List<String> items, boolean remote) throws Exception {
                        for (String id : items) {
                            URL source = %s;
                            %s
                        }
                    }
                    public void read(URL location) throws Exception {
                        location.openStream().close();
                    }
                    public void forward(int count, URL url) throws Exception {
                        read(url);
                    }
                }
                """.formatted(url, use);
    }

    @ParameterizedTest
    @ValueSource(strings = {"URI.create(\"file:/tmp/\" + id).toURL()", "Path.of(id).toUri().toURL()",
            "Paths.get(\"folder\", id).toUri().toURL()", "new java.io.File(id).toURI().toURL()",
            "new URL(\"jar:file:/lib.jar!/\" + id)", "getClass().getResource(id)"})
    public void localSourceStaysLocalAcrossCalls(String source) {
        assertThat(RuleTests.lines(rule, code(source, "source.openStream();"))).isEmpty();
        assertThat(RuleTests.lines(rule, code(source, "forward(1, source);"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"new URL(\"http://example.invalid/\" + id)",
            "new URI(\"https://example.invalid/\" + id).toURL()",
            "URI.create(\"https://example.invalid/%s\".formatted(id)).toURL()",
            "new URL(\"jar:https://example.invalid/archive.jar!/\" + id)",
            "remote ? Path.of(id).toUri().toURL() : new URL(\"https://example.invalid/\" + id)",
            "URI.create(id).toURL()"})
    public void keepsNetworkAndUnknownSchemes(String source) {
        assertThat(RuleTests.lines(rule, code(source, "source.openStream();"))).containsExactly(8);
        assertThat(RuleTests.lines(rule, code(source, "forward(1, source);"))).containsExactly(8);
    }

    @Test
    public void checksBothPathsToTheSameHelper() {
        String source = code("Path.of(id).toUri().toURL()", "send(source, id);")
                .replace("public void read(", """
                        public void send(URL local, String id) throws Exception {
                            read(local);
                            read(URI.create("https://example.invalid/" + id).toURL());
                        }
                        public void read(""");
        assertThat(RuleTests.lines(rule, source)).containsExactly(8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cx.connect()", "cx.getInputStream()", "cx.getOutputStream()",
            "cx.getContent()", "cx.getHeaderField(1)", "consume(cx)"})
    public void distinguishesOpeningAndConsumingAConnection(String use) {
        String source = code("new URL(\"https://example.invalid/\" + id)",
                "URLConnection original = source.openConnection(); URLConnection cx = original; cx.setReadTimeout(40);");
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("cx.setReadTimeout(40)", use))).containsExactly(8);
    }

    @Test
    public void doesNotTrustReassignedFileUrl() {
        String snippet = code("Path.of(id).toUri().toURL()", """
                if (remote) {
                    source = URI.create("https://example.invalid/" + id).toURL();
                }
                source.openStream();""");
        assertThat(RuleTests.lines(rule, snippet)).containsExactly(11);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Path.of(\"folder\").resolve(id).toUri().toURL()",
            "Paths.get(\"data\").normalize().resolve(id).toAbsolutePath().toUri().toURL()",
            "Path.of(\"folder\", \"next\").resolveSibling(id).toUri().toURL()",
            "new java.io.File(\"dir\").toPath().resolve(id).toUri().toURL()",
            "Path.of(\"folder\").resolve(Path.of(id)).toUri().toURL()",
            "Path.of(\"dir\").resolve(id).getParent().resolve(\"child\").toUri().toURL()"
    })
    public void defaultFileSystemSurvivesPathCompositionAndHelpers(String path) {
        assertThat(RuleTests.lines(rule, code(path, "source.openStream();"))).isEmpty();
        assertThat(RuleTests.lines(rule, code(path, "source.openConnection().getInputStream().close();"))).isEmpty();
        assertThat(RuleTests.lines(rule, code(path, "final URL item = source; forward(1, item);"))).isEmpty();
        assertThat(RuleTests.lines(rule, code(path, "use(source.openConnection());")
                .replace("public void read(", """
                        public void use(URLConnection c) throws Exception { c.getInputStream().close(); }
                        public void read("""))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "URI.create(\"file:/dir/\").resolve(id).toURL()",
            "URI.create(\"https://example.invalid\").resolve(id).toURL()",
            "Path.of(URI.create(id)).resolve(\"file\").toUri().toURL()",
            "Path.of(\"data\").resolve(otherPath).toUri().toURL()",
            "vendor.Path.of(\"data\").resolve(id).toUri().toURL()",
            "names.resolve(id).toUri().toURL()"
    })
    public void unknownProviderOrAbsoluteUriCanStillUseNetwork(String path) {
        assertThat(RuleTests.lines(rule, code(path, "source.openStream();"))).hasSize(1);
    }

    @Test
    public void followsALocalPathButChecksReassignment() {
        String job = code("folder.resolve(id).toUri().toURL()", "source.openStream();")
                .replace("for (String id", "Path folder = Path.of(\"data\"); for (String id");
        assertThat(RuleTests.lines(rule, job)).isEmpty();
        assertThat(RuleTests.lines(rule, job.replace("URL source", """
                if (remote) { folder = findRoot(); }
                URL source"""))).hasSize(1);
    }
}
