package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.MapperPerCallRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CachedFactoryPrecisionTest {
    private static final String PROGRAM = """
            import javax.xml.parsers.DocumentBuilderFactory;
            public class Reader {
                private static int builds;
                private volatile DocumentBuilderFactory stored;
                private DocumentBuilderFactory buildFactory() {
                    builds++;
                    return DocumentBuilderFactory.newInstance();
                }
                public DocumentBuilderFactory acquire() {
                    DocumentBuilderFactory item = this.stored;
                    if (item == null) {
                        item = buildFactory();
                        item.setNamespaceAware(true);
                        this.stored = item;
                    }
                    return item;
                }
                public void setOption(boolean option) {
                    this.stored = null;
                }
                public static int run(int[] rows) {
                    Reader reader = new Reader();
                    for (int row : rows) {
                        %s
                        reader.acquire();
                    }
                    return builds;
                }
            }
            """;

    @Test
    public void verifiesReuseAndInvalidationAgainstJdkFactory(@TempDir Path temp) throws Exception {
        for (boolean reset : List.of(false, true)) {
            String program = PROGRAM.formatted(reset ? "reader.setOption(true);" : "");
            Path folder = temp.resolve(reset ? "reset" : "stable");
            try (URLClassLoader loader = RuntimeSamples.compile(folder, Map.of("Reader.java", program))) {
                int[] rows = new int[29];
                Object count = loader.loadClass("Reader").getMethod("run", int[].class).invoke(null, rows);
                assertThat(count).isEqualTo(reset ? rows.length : 1);
            }
            assertThat(RuleTests.lines(new MapperPerCallRule(), program)).as("reset = %s", reset)
                    .hasSize(reset ? 1 : 0);
        }
    }

    private static final String SAMPLE = """
            import com.fasterxml.jackson.databind.ObjectMapper;
            class Converter {
                private ObjectMapper cache;
                private ObjectMapper spare;
                public ObjectMapper get(boolean first) {
                    %s
                    return cache;
                }
                public void process(int[] items) {
                    for (int item : items) { get(item > 0); }
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "if (cache == null) { cache = new ObjectMapper(); }",
            "if (null == this.cache) { this.cache = new ObjectMapper(); }",
            "for (int i = 0; i < 10; i++) { if (cache == null) { cache = new ObjectMapper(); } }",
            "if (cache == null) { ObjectMapper item = new ObjectMapper(); this.cache = item; }",
            "ObjectMapper item = this.cache; if (item == null) { item = new ObjectMapper(); cache = item; }",
            "ObjectMapper item = cache; if (item != null) { return item; }"
                    + " synchronized(this) { item = cache; if(item == null) { item = new ObjectMapper(); cache = item; } }",
            "ObjectMapper item = this.cache; if (item == null) { "
                    + "if(first) {item = new ObjectMapper();} else {item = spare;} this.cache = item; }"
    })
    public void noPerElementCostAfterTheFirstSuccessfulWrite(String body) {
        assertThat(RuleTests.lines(new MapperPerCallRule(), SAMPLE.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ObjectMapper once = cache; for (int i = 0; i < 10; i++) { if(once == null) { cache = new ObjectMapper(); } }",
            "if (cache == null) { spare = new ObjectMapper(); }",
            "if (cache == null || first) { cache = new ObjectMapper(); }",
            "if (cache != null) { cache = new ObjectMapper(); }",
            "if (cache == null) { cache = new ObjectMapper(); } cache = null;",
            "cache = null; if (cache == null) { cache = new ObjectMapper(); }",
            "ObjectMapper item = cache; if (item == null) { item = new ObjectMapper(); }",
            "ObjectMapper item = cache; item = null; if (item == null) { item = new ObjectMapper(); cache = item; }",
            "ObjectMapper item = cache; if (item == null) { item = new ObjectMapper(); if (first) { cache = item; } }",
            "ObjectMapper item = cache; if (item == null) { item = new ObjectMapper(); if (first) { return item; } cache = item; }",
            "ObjectMapper item = cache; if (item == null) { item = new ObjectMapper(); item = spare; cache = item; }",
            "ObjectMapper cache = null; if (cache == null) { cache = new ObjectMapper(); }",
            "if (cache == null) { for (int i = 0; i < 10; i++) { cache = new ObjectMapper(); } }",
            "if (cache == null) { ObjectMapper item = new ObjectMapper(); if (first) { cache = item; } }"
    })
    public void aNullTestAloneIsNotACache(String body) {
        assertThat(RuleTests.lines(new MapperPerCallRule(), SAMPLE.formatted(body))).hasSize(1);
    }

    @Test
    public void creationPerReceiverOrAnAdditionalCallMustStayVisible() {
        String normal = SAMPLE.formatted("if (cache == null) { cache = new ObjectMapper(); }");
        assertThat(RuleTests.lines(new MapperPerCallRule(), normal.replace("get(item > 0)", "new Converter().get(item > 0)")))
                .hasSize(1);
        assertThat(RuleTests.lines(new MapperPerCallRule(), normal.replace("int[] items", "Converter[] items")
                .replace("int item : items", "Converter item : items").replace("get(item > 0)", "item.get(true)")))
                .hasSize(1);
        assertThat(RuleTests.lines(new MapperPerCallRule(), PROGRAM.formatted("reader.buildFactory();"))).hasSize(1);
        assertThat(RuleTests.lines(new MapperPerCallRule(), PROGRAM.formatted("")
                .replace("private volatile", "public volatile"))).hasSize(1);
    }
}
