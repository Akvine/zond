package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameter;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterUtils;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.EmptyJdbcBatchRule;
import ru.akvine.zond.rules.support.SpringJdbcParameters;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchBindingPrecisionTest {
    @Test
    public void namedParameterGrammarAgreesWithSpringIncludingDelimitersAndPropertyPaths() {
        for (String query : List.of(
                "update invoice set amount=:order.total where id=:{receipt-id}",
                "select * from t where token=&key and kind=:kind::int",
                "select :items[0].id, :items[1].id, :user, :user",
                "select ':ignored', :one /* :no */ -- :comment\n, :two",
                "select :a, arr[:id], :b, flag ?? 'key', flag ?& array['a']",
                "select \\:notAParameter, :real")) {
            List<String> expected = NamedParameterUtils.buildSqlParameterList(
                    NamedParameterUtils.parseSqlStatement(query), new MapSqlParameterSource()).stream()
                    .map(SqlParameter::getName).map(name -> ":" + name).toList();
            assertThat(SpringJdbcParameters.parse(query, true).orElseThrow().tokens())
                    .as(query).extracting(token -> token.value()).containsExactlyElementsOf(expected);
        }
    }

    @Test
    public void branchCorrelationsAndJsonOperatorsDoNotCreateExtraBindings() {
        assertThat(check("""
                String sql = flag ? "update t set state=? where id=?" : "update t set state=?";
                Object[] values = flag ? new Object[]{"ready", 1} : new Object[] {"ready"};
                jdbc.batchUpdate(sql, Collections.singletonList(values));
                jdbc.batchUpdate("update t set active=true where body ?? 'key' and id=?",
                        List.<Object[]>of(new Object[] {1}));
                jdbc.batchUpdate("update t set active=true where body ? 'key' and id=?",
                        List.<Object[]>of(new Object[] {1}));
                named.batchUpdate("delete from t where id=:{key} and flag=:flag::boolean", new Map[] {
                    Map.of("key", 1, "flag", true, "ignored", "v"), Map.of("key", 2, "flag", false) });
                """)).isEmpty();
    }

    @Test
    public void followsConditionalShapeOnTheSamePathAndPreservesRowNumbers() {
        List<Violation> issues = check("""
                String sql = flag ? "update t set state=? where id=?" : "update t set state=?";
                Object[] wrong = flag ? new Object[] {"x"} : new Object[] {"ready"};
                jdbc.batchUpdate(sql, Collections.singletonList(wrong));
                jdbc.batchUpdate("insert into t values(?,?)", List.of(new Object[] {1, 2}, new Object[] {3}));
                """);
        assertThat(issues).hasSize(2).anySatisfy(issue ->
                assertThat(issue.message()).contains("строке 2", "предыдущей"));
    }

    @Test
    public void mutableArrayAndListEscapesInvalidateTheProofButAnExplicitClearResetsTheRows() {
        String body = """
                Map[] maps = { Map.of("notId", 1) };
                maps[0] = Map.of("id", 1);
                named.batchUpdate("delete from t where id=:id", maps);
                List<Object[]> rows = new ArrayList<>();
                rows.add(new Object[] {1});
                change(rows);
                jdbc.batchUpdate("insert into t values (?,?)", rows);
                List<Object[]> empty = new ArrayList<>(16);
                empty.add(new Object[] {1});
                empty.clear();
                jdbc.batchUpdate("insert into t values (?,?)", empty);
                """;
        assertThat(check(body)).isEmpty();
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), source(body))).containsExactly(14);
    }

    @Test
    public void loopsConditionalAddsAndCapacityAreNotBatchSizeProofs() {
        String body = """
                List<Object[]> input = new ArrayList<>(1);
                for (String value : other) { input.add(new Object[] { value, 2 }); }
                jdbc.batchUpdate("insert into t values(?,?)", input);
                List<Object[]> more = new ArrayList<>();
                if (flag) { more.add(new Object[] {1,2}); }
                jdbc.batchUpdate("insert into t values(?,?)", more);
                """;
        assertThat(check(body)).isEmpty();
        assertThat(RuleTests.lines(new EmptyJdbcBatchRule(), source(body))).isEmpty();
    }

    @Test
    public void directNamedKeysSupportAdditionalSpringSyntaxWithoutTreatingJpaAsJdbc() {
        List<Violation> issues = check("""
                named.update("delete from t where id=:{request-id}", Map.of("request", 4));
                named.update("delete from t where id=:{request-id}", Map.of("request-id", 4));
                named.update("delete from t where id=&request.id", Map.of("request", 4));
                named.update("delete from t where id=&request.id", Map.of("request.id", 4));
                otherJdbc.batchUpdate("insert into t values (?)", Collections.singletonList(new Object[] {}));
                """);
        assertThat(issues).hasSize(2).anySatisfy(issue -> assertThat(issue.message()).contains(":request-id"))
                .anySatisfy(issue -> assertThat(issue.message()).contains(":request.id"));
    }

    @Test
    public void matchingFirstRowDoesNotMaskMissingNamesOrASetterIndexOutsideTheRange() {
        List<Violation> issues = check("""
                named.batchUpdate("insert into t values(:id,:amount)", SqlParameterSourceUtils.createBatch(
                        Map.of("id", 1, "amount", 10), Map.of("id", 2, "price", 20)));
                jdbc.batchUpdate("delete from t where id=?", List.of(1,2), 50, (statement,id) -> statement.setInt(2,id));
                """);
        assertThat(issues).hasSize(2).anySatisfy(issue -> assertThat(issue.message()).contains("amount", "строке 2"));
    }

    private List<Violation> check(String body) {
        return RuleTests.check(new DaoQueryParameterMismatchRule(), source(body));
    }

    private String source(String body) {
        return """
                class Writer {
                    public void save(JdbcTemplate jdbc, NamedParameterJdbcTemplate named, boolean flag,
                                     vendor.JdbcTemplate otherJdbc, List<String> other) {
                """ + body + "    }\n}\n";
    }
}
