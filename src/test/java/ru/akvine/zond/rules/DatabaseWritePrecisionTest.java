package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.FlushInLoopRule;
import ru.akvine.zond.rules.performance.MissingBatchProcessingRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DatabaseWritePrecisionTest {
    private static final String PROGRAM = """
            import java.sql.*;
            import java.util.*;
            import java.util.stream.*;
            import java.util.function.*;
            import jakarta.persistence.EntityManager;
            import org.springframework.jdbc.core.*;
            import org.springframework.jdbc.core.simple.JdbcClient;
            import org.springframework.data.jpa.repository.JpaRepository;
            interface Catalog extends JpaRepository<Entry, Long> {}
            class Writer {
                EntityManager em;
                JdbcTemplate jdbc;
                JdbcClient client;
                Catalog catalog;
                public void write(Connection conn, Statement st, List<Entry> values, int n) throws Exception {
                    List<Integer> ids = IntStream.rangeClosed(1, n).boxed().toList();
                    String sql = "update ledger set note='sensitive-value' where id=?";
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        %s
                    }
                }
                %s
            }
            """;

    public static List<Violation> writes(String body) {
        return RuleTests.check(new MissingBatchProcessingRule(21), PROGRAM.formatted(body, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc.update(sql, id);",
            "jdbc.execute(\"update ledger set cost=2 where id=\" + id);",
            "client.sql(sql).param(id).update();",
            "JdbcClient.StatementSpec action=client.sql(sql).param(id); action.update();",
            "ps.setInt(1, id); ps.execute();",
            "st.executeLargeUpdate(\"update ledger set price=0 where id=\" + id);",
            "ps.setInt(1,id); ps.executeLargeUpdate();",
            "st.addBatch(sql); st.executeBatch();",
            "ps.addBatch(); PreparedStatement alias=ps; alias.executeLargeBatch();",
            "ps.addBatch(); ps.clearBatch(); ps.addBatch(); ps.executeBatch();",
            "jdbc.batchUpdate(sql,Collections.singletonList(new Object[]{id}));",
            "jdbc.batchUpdate(sql,List.<Object[]>of(new Object[]{id}));",
            "List<Object[]> list = new ArrayList<>(); list.add(new Object[]{id}); jdbc.batchUpdate(sql,list);",
            "jdbc.execute(sql,(PreparedStatementCallback<Integer>)(item->{item.setInt(1,id);return item.executeUpdate();}));"
    })
    public void detectsActualSingleRowExecutionsWithoutIncludingLiterals(String update) {
        String normal = "for (int id : ids) { " + update + " }";
        assertThat(writes(normal)).singleElement().satisfies(
                finding -> assertThat(finding.message()).doesNotContain("sensitive-value", "update ledger"));
        assertThat(writes(normal.replace(update, update + "break;"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int id:ids) { ps.setInt(1,id); ps.addBatch(); } ps.executeBatch();",
            "for (int id:ids) { ps.addBatch(); ps.addBatch(); ps.executeBatch(); }",
            "for (int id:ids) { ps.addBatch(); st.executeBatch(); } ps.executeBatch();",
            "for (int id:ids) { ps.addBatch(); if (id==n) { ps.executeBatch(); } }",
            "for (int id:ids) { jdbc.batchUpdate(new String[]{sql,sql}); }",
            "for (int id:ids) { jdbc.batchUpdate(sql, List.<Object[]>of(new Object[]{id},new Object[]{id})); }",
            "for (int id:ids) { try (PreparedStatement p=conn.prepareStatement(sql)) {p.executeUpdate();} break; }",
            "ids.stream().map(id -> jdbc.update(sql,id)).count();",
            "ids.stream().map(id -> jdbc.update(sql,id)).findFirst();",
            "ids.stream().map(id -> jdbc.update(sql,id));",
            "for(int id:ids){ st.execute(\"select 'update ledger' from history\"); }"
    })
    public void ignoresGroupedWritesReadsAndOperationsThatRunAtMostOnce(String body) {
        assertThat(writes(body)).isEmpty();
    }

    @Test
    public void arraySizeAndExplicitBatchSizeAreDifferent() {
        String code = "jdbc.batchUpdate(sql,ids,1,(p,v)->p.setInt(1,v));";
        assertThat(writes(code)).hasSize(1);
        assertThat(writes(code.replace(",1,", ",50,"))).isEmpty();
        assertThat(writes(code.replace(",ids,", ",List.of(1),"))).isEmpty();
        assertThat(writes("for(int i:ids){if(i%10==0){ps.addBatch();ps.executeBatch();}}")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"used==limit", "used>=limit", "limit<=used", "used%limit==0",
            "used==limit || i==ids.size()-1", "i+1==ids.size() || limit==used", "used%limit==0 || i==n-1"})
    public void recognizesTheResetAndLastPartialBatch(String test) {
        String code = """
                int limit = 100;
                int used = 0;
                for (int i=0; i<ids.size(); i++) {
                    ps.setInt(1,ids.get(i));
                    ps.addBatch();
                    used++;
                    if (%s) {
                        ps.executeBatch();
                        used=0;
                    }
                }
                ps.executeBatch();
                """.formatted(test);
        assertThat(writes(code)).isEmpty();
        assertThat(writes(code.replace("100", "1"))).hasSize(1);
        assertThat(writes(code.replace(test, "used==limit || i>=1"))).hasSize(1);
    }

    @Test
    public void matchesSqlAndRepetitionOnTheSameCallPath() {
        String code = """
                try (PreparedStatement selected = conn.prepareStatement("select id from ledger")) {
                    send(selected);
                    for (int id:ids) { relay(ps); }
                }
                """;
        String tools = """
                public void send(PreparedStatement p) throws Exception { p.execute(); }
                public void relay(PreparedStatement p) throws Exception { send(p); }
                """;
        MissingBatchProcessingRule rule = new MissingBatchProcessingRule();
        String source = PROGRAM.formatted(code, tools);
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(finding -> assertThat(finding.steps()).isEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).hasSize(2);
            assertThat(finding.message()).contains("Writer.write").doesNotContain("sensitive-value");
        });
        String swapped = code.replace("send(selected)", "send(ps)").replace("relay(ps)", "relay(selected)");
        assertThat(RuleTests.check(rule, PROGRAM.formatted(swapped, tools))).isEmpty();
    }

    @Test
    public void followsRealMethodReferencesAndCatchesAcrossFiles() {
        Map<String, String> sources = Map.of("Writer.java", PROGRAM.formatted("""
                Sink sink = new Sink();
                ids.forEach(sink::store);
                for (int id : ids) {
                    try { accept(id); } catch (RuntimeException error) { sink.fail(id); }
                }
                """, ""), "Sink.java", """
                import org.springframework.jdbc.core.JdbcTemplate;
                class Sink {
                    JdbcTemplate db;
                    public void store(int id) { db.update("update ledger set ready=true where id=?", id); }
                    public void fail(int id) { db.update("update ledger set ready=false where id=?", id); }
                }
                """);
        List<Violation> findings = RuleTests.checkProject(new MissingBatchProcessingRule(), sources);
        assertThat(findings).hasSize(2);
        assertThat(findings.getLast().confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        assertThat(findings.getLast().message()).contains("при обработке ошибки");
        assertThat(writes("ids.stream().map(id -> \"update ledger set ready=true where id=\"+id).forEach(jdbc::execute);"))
                .hasSize(1);
        assertThat(writes("ids.stream().map(id -> \"select 1\").forEach(jdbc::execute);")).isEmpty();
        assertThat(writes("Consumer<String> op=jdbc::update; List<String> sqls=getStatements(); sqls.forEach(op);")).hasSize(1);
        assertThat(writes("values.forEach(em::persist);")).singleElement().satisfies(
                finding -> assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (Entry row:values){if(row!=null){em.flush();}}",
            "values.forEach(catalog::saveAndFlush);",
            "values.forEach(row->catalog.saveAllAndFlush(List.of(row)));",
            "values.stream().map(row->catalog.saveAndFlush(row)).toList();",
            "for (Entry row:values){em.unwrap(org.hibernate.Session.class).flush();}",
            "for (Entry row:values){sync(row);}",
            "int i=0; for(Entry row:values){if(++i%1==0){em.flush();}}"
    })
    public void detectsRepeatedSynchronizationAtActualExecution(String body) {
        String source = PROGRAM.formatted(body, "public void sync(Entry row){catalog.saveAndFlush(row);}");
        assertThat(RuleTests.check(new FlushInLoopRule(21), source)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "java.io.PrintWriter writer=out();for(Entry row:values){ writer.flush(); }",
            "Cache cache=new Cache(); for(Entry row: values){cache.flush();cache.saveAndFlush(row);}",
            "int i=0;for(Entry row:values){if(++i%100==0){em.flush();}}",
            "int i=0;for(Entry row:values){if(++i%100!=0){continue;}em.flush();}",
            "values.stream().map(catalog::saveAndFlush).count();",
            "values.stream().map(row->catalog.saveAndFlush(row)).findFirst();",
            "for(Entry row:values){catalog.saveAllAndFlush(List.of(row,other));}"
    })
    public void skipsOtherApisAndActualFlushIntervals(String body) {
        String source = PROGRAM.formatted(body, "public class Cache { public void flush(){} public void saveAndFlush(Entry e){} }");
        assertThat(RuleTests.check(new FlushInLoopRule(21), source)).isEmpty();
    }
}
