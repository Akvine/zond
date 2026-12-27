package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.ElasticCursorSortRule;
import ru.akvine.zond.rules.logical.ElasticNegativePageRule;
import ru.akvine.zond.rules.logical.ElasticScrollConflictRule;
import ru.akvine.zond.rules.logical.ElasticSnapshotConflictRule;
import ru.akvine.zond.rules.performance.ElasticResultWindowRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ElasticSearchPrecisionTest {
    private static final String DAO = """
            import co.elastic.clients.elasticsearch.core.SearchRequest;
            class Invoices {
                public SearchRequest build(boolean enabled, int offset) {
                    %s
                }
            }
            """;

    @Test
    public void computesOnlyTheEffectiveScalarParameters() {
        ElasticResultWindowRule rule = new ElasticResultWindowRule();
        String body = """
                SearchRequest.Builder request = new SearchRequest.Builder().from(9998);
                request.size(2);
                return request.size(3).build();
                """;
        assertThat(RuleTests.check(rule, DAO.formatted(body))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(body.replace("size(3)", "size(1)")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.replace("size(3)", "size(offset)")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.replace("size(3)", "size(Integer.MAX_VALUE)"))))
                .hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(body).replace("co.elastic.clients.elasticsearch.core", "vendor")))
                .isEmpty();
    }

    @Test
    public void excludesConditionalChangesEscapedReferencesAndExternalJson() {
        ElasticNegativePageRule rule = new ElasticNegativePageRule();
        String body = """
                SearchRequest.Builder request = new SearchRequest.Builder();
                request.from(-2);
                %s
                return request.build();
                """;
        assertThat(RuleTests.check(rule, DAO.formatted(body.formatted("int limit = 5;")))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(body.formatted("if (enabled) { request.from(1); }")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.formatted("customize(request);")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.formatted("request.withJson(json);")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.formatted("request.from(null);")))).isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.formatted("request.from(0);")))).isEmpty();
    }

    @Test
    public void accumulatesSortAndSearchAfterAcrossStatements() {
        ElasticCursorSortRule rule = new ElasticCursorSortRule();
        String body = """
                return SearchRequest.of(q -> {
                    q.sort(x -> x.field(f -> f.field("time")));
                    q.sort(x -> x.field(f -> f.field("id")));
                    return q.searchAfter(3L);
                });
                """;
        assertThat(RuleTests.check(rule, DAO.formatted(body))).hasSize(1);
        assertThat(RuleTests.check(rule, DAO.formatted(body.replace("q.searchAfter", "q.searchAfter(2L).searchAfter"))))
                .isEmpty();
        assertThat(RuleTests.check(rule, DAO.formatted(body.replace("q.sort", "if (enabled) { q.from(0); } q.sort"))))
                .isEmpty();
    }

    @Test
    public void namesTheOffendingOptionAndHonoursResets() {
        ElasticScrollConflictRule rule = new ElasticScrollConflictRule();
        String scroll = "return SearchRequest.of(q -> q.scroll(t -> t.time(\"1m\")).trackTotalHits(t -> t.count(5)));";
        assertThat(RuleTests.check(rule, DAO.formatted(scroll))).singleElement().satisfies(warning ->
                assertThat(warning.message()).contains("track_total_hits").doesNotContain("collapse"));
        assertThat(RuleTests.check(rule, DAO.formatted(scroll.replace("count(5)", "enabled(true)")))).isEmpty();
        String pit = "return SearchRequest.of(q -> q.pit(p -> p.id(\"snap\")).routing(\"key\"));";
        ElasticSnapshotConflictRule snapshot = new ElasticSnapshotConflictRule();
        assertThat(RuleTests.check(snapshot, DAO.formatted(pit))).singleElement().satisfies(warning ->
                assertThat(warning.message()).contains("routing").doesNotContain("preference"));
        assertThat(RuleTests.check(snapshot, DAO.formatted(pit.replace("routing(\"key\")", "routing(\"key\").routing(null)"))))
                .isEmpty();
    }
}
