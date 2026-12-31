package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class LoopInvocationPrecisionTest {
    private static final String JDBC = """
            import java.util.*;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.jdbc.core.simple.JdbcClient;
            class Ledger {
                JdbcTemplate jdbc;
                JdbcClient client;
                String sql;
                public long lookup(long id) { return jdbc.queryForObject(sql, Long.class, id); }
                public void visit(List<Long> ids) {
                    %s
                }
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.checkProject(new RepositoryCallInLoopRule(), Map.of("Ledger.java", JDBC.formatted(code)));
    }

    public static List<String> operations() {
        String fn = "java.util.function.Function<Integer,Integer> calculate=gateway::save;";
        String supplier = "java.util.function.Supplier<Integer> task=()->gateway.save(1);";
        String cache = "Map<Integer,Integer> values=new HashMap<>();";
        String compute = "values.computeIfAbsent(3, x->Objects.requireNonNull(gateway.save(x)));";
        return List.of(
                fn + "items.forEach(calculate::apply);",
                fn + "items.stream().map(calculate::apply).count();",
                fn + "items.stream().map(calculate.andThen(x->x+1)).toList();",
                fn + "items.stream().map(calculate.compose((Integer x)->x+1)).findFirst();",
                fn + "for(int id:items){calculate.apply(id);}",
                fn + "for(int id:items){calculate.apply(id);break;}",
                supplier + "items.forEach(i->task.get());",
                supplier + "for(int id:ids){Optional.<Integer>empty().orElseGet(task);}",
                supplier + "for(int id:ids){Optional.of(id).orElseGet(task);}",
                "for(int id:ids){" + supplier + "}",
                "for(int id:ids){" + supplier + "task.get();}",
                "for(int i=0;i<ids.length;i++){if(i==2){gateway.save(ids[i]);}}",
                "for(int i=0;i<ids.length;i++){if(i==1||i==2){gateway.save(ids[i]);}}",
                "for(int i=0;i<ids.length;i++){if(i!=1){continue;}gateway.save(ids[i]);}",
                "for(int i=0;i<items.size();i++){if(i+1==items.size()){gateway.save(i);}}",
                "for(int i=0;i<items.size();i++){if(i>=items.size()-1){gateway.save(i);}}",
                "for(int i=0;i<items.size();i++){if(i<1){gateway.save(i);}}",
                "for(int i=0;i<ids.length;i++){if(i==2){for(int id:items){gateway.save(id);}}}",
                "boolean done=false;for(int id:ids){if(!done){gateway.save(id);done=true;}}",
                "boolean done=false;for(int id:ids){if(!done){gateway.save(id);done=true;}if(id==3){done=false;}}",
                "for(int id:ids){boolean done=false;if(!done){gateway.save(id);done=true;}}",
                cache + compute,
                cache + "for(int i:items){" + compute + "values.size();}",
                cache + "items.forEach(i->{" + compute + "});",
                cache + "for(int i:items){for(int id:ids){" + compute + "}}",
                cache + "Map<Integer,Integer> alias=values;for(int i:items){" + compute + "alias.clear();}",
                cache + "int key=items.getFirst();for(int i:items){" + compute.replace("(3,", "(key,") + "}",
                cache + "for(int i:items){" + compute.replace("(3,", "(i,") + "}",
                cache + "for(int i:items){" + compute.replace("(3,", "(i,") + "break;}",
                "for(int i:items){" + cache + "for(int id:ids){" + compute + "}}"
        );
    }

    @Test
    public void comparesLoopFindingsWithObservedCallsForDatabaseAndHttp(@TempDir Path temp) throws Exception {
        Map<String, String> examples = new LinkedHashMap<>();
        for (boolean database : List.of(true, false)) {
            for (String operation : operations()) {
                String name = (database ? "Database" : "Remote") + examples.size();
                examples.put("probes/" + name + ".java", StreamDemandPrecisionTest.program(name, database, operation));
            }
        }
        DataCallbackPrecisionTest.assertInvocations(temp, examples);
    }

    @Test
    public void nullFromTheSameQueryMayLeaveTheMapEmpty() throws Exception {
        String snippet = """
                Map<Long,Long> values = new HashMap<>();
                for (long id : ids) {
                    values.computeIfAbsent(1L, x -> jdbc.queryForObject(sql, Long.class, x));
                }
                """;
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:loopNull")) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            for (boolean nullable : List.of(true, false)) {
                Map<Long, Long> values = new HashMap<>();
                AtomicInteger calls = new AtomicInteger();
                String sql = nullable ? "select cast(null as bigint) where ? = 1" : "select 7 where ? = 1";
                for (long id : List.of(1L, 2L, 3L)) {
                    values.computeIfAbsent(1L, key -> {
                        calls.incrementAndGet();
                        return jdbc.queryForObject(sql, Long.class, key);
                    });
                }
                assertThat(calls.get()).isEqualTo(nullable ? 3 : 1);
            }
        }
        assertThat(scan(snippet)).singleElement().satisfies(finding -> {
            assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(finding.message()).contains("null");
        });
        String read = "jdbc.queryForObject(sql, Long.class, x)";
        for (String required : List.of("lookup(x)", "Objects.requireNonNull(" + read + ")",
                "jdbc.query(sql, (row, index) -> row.getLong(1), x).getFirst()",
                "client.sql(sql).param(x).query(Long.class).single()", read + ".longValue()",
                "{return Objects.requireNonNull(" + read + ");}")) {
            assertThat(scan(snippet.replace(read, required))).as(required).isEmpty();
        }
        assertThat(scan(snippet.replace("x -> " + read, "this::lookup"))).isEmpty();
        assertThat(scan(snippet.replace("x -> " + read, "this::lookup").replace("1L,", "id,"))).hasSize(1);
    }

    @Test
    public void preservesRepeatsForChangesEscapesAndCustomMaps() {
        String loop = """
                Map<Long,Long> mem = new HashMap<>();
                for (long id : ids) {
                    mem.computeIfAbsent(1L, x -> lookup(x));
                }
                """;
        assertThat(scan(loop)).isEmpty();
        for (String action : List.of("mem.clear();", "mem.remove(id);", "mem.put(1L, null);", "modify(mem);")) {
            assertThat(scan(loop.replace("lookup(x));", "lookup(x));" + action))).as(action).hasSize(1);
        }
        assertThat(scan(loop.replace("new HashMap<>()", "new HashMap<Long,Long>() {}"))).hasSize(1);
        assertThat(scan(loop.replace("for (long", "publish(mem); for (long"))).hasSize(1);
        assertThat(scan(loop.replace("for (long id : ids) {", "ids.parallelStream().forEach(id -> {")
                .replace("}", "});"))).hasSize(1);
    }

    @Test
    public void avoidsShowingTheSqlOrArgumentsInTheReport() {
        String call = """
                for (long id : ids) {
                    client.sql("select partner_token from confidential_data where id=?")
                          .param(id).query(String.class).list();
                }
                """;
        assertThat(scan(call)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("list").doesNotContain("partner_token", "confidential_data");
            assertThat(finding.steps().toString()).doesNotContain("partner_token", "confidential_data");
        });
    }
}
