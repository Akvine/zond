package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MyBatisLoopPrecisionTest {
    private static final String CONTRACT = """
            package p;
            public interface Lookup {
                int fetch(int id);

                default int fetch(int id, boolean local) {
                    return id;
                }

                default int convert(int id) {
                    return id;
                }
            }
            """;
    private static final String OPERATION = """
            package p;
            import java.util.*;
            import java.util.function.*;
            import org.apache.ibatis.session.SqlSession;

            class Local implements Lookup {
                public int fetch(int id) { return id; }
            }

            class Service {
                public void process(Lookup q, List<Integer> ids, SqlSession session) {
                    %s
                }

                public void invoke(Lookup port, int id, boolean enabled) {
                    if (enabled) {
                        port.fetch(id);
                    }
                }

                public void wrapper(int id, Lookup q, boolean first, boolean second) {
                    invoke(q, id, first);
                    invoke(q, id, second);
                }
            }
            """;
    private static final String XML = """
            <?xml version="1.0"?>
            <mapper
                namespace="p.Lookup">
                <select id="fetch" resultType="int">select marker from records where id = #{id}</select>
            </mapper>
            """;
    private static final Path XML_PATH = Path.of("src/main/resources/queries/lookup.xml");

    public static List<Violation> scan(String body, String xml, boolean explain) {
        List<SourceFile> files = RuleTests.project(Map.of(
                "p/Lookup.java", CONTRACT,
                "p/Orders.java", "package p; public interface Orders extends Lookup {}",
                "p/Sales.java", "package p; public interface Sales extends Orders {}",
                "p/Service.java", OPERATION.formatted(body)));
        TextFile mapping = new TextFile(XML_PATH, xml.lines().toList(), TextFileType.MYBATIS_MAPPER);
        RepositoryCallInLoopRule rule = new RepositoryCallInLoopRule();
        rule.setSettings(new RuleSettings(new MockEnvironment()
                .withProperty("zond.report.explain-paths", Boolean.toString(explain))));
        return rule.checkContext(new ScanContext(Path.of("."), files, List.of(), List.of(mapping)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int id : ids) { q.fetch(id); }",
            "ids.forEach(q::fetch);",
            "ids.stream().map(q::fetch).toList();",
            "Consumer<Integer> read=q::fetch; ids.forEach(read);",
            "for (int id : ids) { invoke(q, id, true); }",
            "for (int id : ids) { wrapper(id, q, false, true); }",
            "for (int id : ids) { wrapper(id, q, true, false); }",
            "for (int id : ids) { session.getMapper(Lookup.class).fetch(id); }",
            "Lookup port=new Local(); port=q; for (int id : ids) { port.fetch(id); }"
    })
    public void resolvesXmlWithoutInferringPersistenceFromTheTypeName(String body) {
        assertThat(scan(body, XML, false)).singleElement().satisfies(issue -> {
            assertThat(issue.ruleCode()).isEqualTo("jr:63");
            assertThat(issue.message()).contains("MyBatis").doesNotContain("marker", "records", "#{");
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
            assertThat(issue.steps()).isNullOrEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int id : ids) { q.fetch(id, true); }",
            "for (int id : ids) { q.convert(id); }",
            "for (int id : ids) { if (false) { q.fetch(id); } }",
            "if (false) { ids.forEach(q::fetch); }",
            "ids.stream().map(q::fetch).count();",
            "ids.stream().limit(1).forEach(q::fetch);",
            "for (int id : ids) { q.fetch(id); break; }",
            "for (int id : ids) { invoke(q, id, false); }",
            "for (int id : ids) { invoke(new Local(), id, true); }",
            "for (int id : ids) { wrapper(id, q, false, false); }",
            "Lookup local=new Local(); ids.forEach(local::fetch);",
            "Lookup local=q; local=new Local(); for (int id : ids) { local.fetch(id); }",
            "Consumer<Integer> read=q::fetch;",
            "for (int id : ids) { Runnable r=() -> q.fetch(id); }"
    })
    public void skipsOtherOverloadsOrdinaryObjectsAndUnexecutedOperations(String body) {
        assertThat(scan(body, XML, true)).isEmpty();
    }

    @Test
    public void identifiesACommandInASpecificAdapterAsConditional() {
        String mapping = XML.replace("p.Lookup", "p.Sales");
        assertThat(scan("for (int id : ids) { q.fetch(id); }", mapping, true)).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.steps()).extracting(Violation.Step::file).containsExactly(Path.of("p/Service.java"), XML_PATH);
            assertThat(issue.steps().getLast().line()).isEqualTo(4);
            assertThat(issue.steps().getLast().action()).contains("возможных");
        });
        String direct = "for (int id : ids) { session.getMapper(Sales.class).fetch(id); }";
        assertThat(scan(direct, mapping, true)).singleElement()
                .satisfies(issue -> assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE));
    }

    @Test
    public void requiresTheRightTypeAndAnExecutableCommandInWellFormedXml() {
        String body = "ids.forEach(q::fetch);";
        assertThat(scan(body, XML.replace("p.Lookup", "other.Lookup"), true)).isEmpty();
        assertThat(scan(body, XML.replace("id=\"fetch\"", "id=\"other\""), true)).isEmpty();
        assertThat(scan(body, XML.replace("<select ", "<sql ").replace("</select>", "</sql>"), true)).isEmpty();
        assertThat(scan(body, XML.replace("</mapper>", ""), true)).isEmpty();
        assertThat(scan(body, XML.replace("resultType", "databaseId=\"vendor\" resultType"), true))
                .singleElement().satisfies(issue -> assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION));
        assertThat(TextFileType.of(XML_PATH, XML.lines().toList())).contains(TextFileType.MYBATIS_MAPPER);
        assertThat(TextFileType.of(XML_PATH, List.of("<mappers>", "<mapper resource=\"x\"/>", "</mappers>")))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Select", "SelectProvider", "Update", "Delete", "Insert",
            "UpdateProvider", "DeleteProvider", "InsertProvider"})
    public void recognizesImportedCommandsAndIgnoresUnrelatedAnnotations(String annotation) {
        String args = annotation.endsWith("Provider") ? "type=Provider.class, method=\"sql\"" : "\"statement\"";
        String code = """
                import java.util.List;
                import org.apache.ibatis.annotations.%s;
                interface Queries {
                    @%s(%s)
                    int read(int id);
                }
                class Provider {
                    public static String sql() { return "statement"; }
                }
                class Consumer {
                    public void process(List<Integer> ids, Queries queries) {
                        ids.forEach(queries::read);
                    }
                }
                """.formatted(annotation, annotation, args);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code)).containsExactly(12);
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), code.replace("org.apache.ibatis", "custom"))).isEmpty();
    }

    @Test
    public void takesBinaryNamesOfNestedInterfacesFromTheXmlNamespace() {
        String code = """
                package p;
                import java.util.List;
                class Outer {
                    public interface Reader { int fetch(int id); }
                    public void read(List<Integer> ids, Reader mapper) {
                        ids.forEach(mapper::fetch);
                    }
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of("p/Outer.java", code));
        List<String> xml = XML.replace("p.Lookup", "p.Outer$Reader").lines().toList();
        TextFile mapping = new TextFile(XML_PATH, xml, TextFileType.MYBATIS_MAPPER);
        RepositoryCallInLoopRule rule = new RepositoryCallInLoopRule();
        assertThat(rule.checkContext(new ScanContext(Path.of("."), sources, List.of(), List.of(mapping)))).hasSize(1);
        TextFile testFile = new TextFile(Path.of("src/test/resources/q.xml"), xml, TextFileType.MYBATIS_MAPPER);
        assertThat(rule.checkContext(new ScanContext(Path.of("."), sources, List.of(), List.of(testFile)))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "IntUnaryOperator task=q::fetch; task.applyAsInt(id);",
            "Integer[] row={id}; Arrays.stream(row).forEach(q::fetch);",
            "Runnable task=() -> q.fetch(id); if (enabled) { task.run(); }"
    })
    public void tracesAnApplicationInsideAHelper(String action) {
        String source = """
                package p;
                import java.util.*;
                import java.util.function.*;
                class Consumer {
                    public void call(Lookup q, List<Integer> ids) {
                        for (int id : ids) {
                            wrap(q, id, true);
                        }
                    }
                    public void wrap(Lookup q, int id, boolean enabled) {
                        %s
                    }
                }
                """.formatted(action);
        TextFile mapping = new TextFile(XML_PATH, XML.lines().toList(), TextFileType.MYBATIS_MAPPER);
        List<SourceFile> sources = RuleTests.project(Map.of("p/Consumer.java", source, "p/Lookup.java", CONTRACT));
        ScanContext context = new ScanContext(Path.of("."), sources, List.of(), List.of(mapping));
        assertThat(new RepositoryCallInLoopRule().checkContext(context)).extracting(Violation::line).containsExactly(7);
    }

    @Test
    public void excludesUnusedMethodReferencesAndUnrelatedDefaultMethods() {
        String source = """
                import java.util.List;
                import java.util.function.IntUnaryOperator;
                interface Read {
                    @org.apache.ibatis.annotations.Select("select 1")
                    int fetch(int id);
                }
                interface Local extends Read {
                    default int fetch(int id) { return id; }
                }
                class Consumer {
                    public void call(List<Integer> ids, Local local, Read db) {
                        ids.forEach(local::fetch);
                        for (int id : ids) {
                            ignore(db, id);
                        }
                    }
                    public void ignore(Read db, int id) {
                        IntUnaryOperator unused = db::fetch;
                        List.of(id).stream().map(db::fetch).count();
                    }
                }
                """;
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(), source)).isEmpty();
    }
}
