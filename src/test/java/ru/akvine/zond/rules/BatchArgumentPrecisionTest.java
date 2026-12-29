package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchArgumentPrecisionTest {
    private static final String TEMPLATE = """
            import java.util.*;
            class Reader {
                private OrderRepository repo;
                public void run(List<Long> ids) {
                    %s
                }
                public void bulk(List<Long> selected) { repo.findAllById(List.copyOf(selected)); }
                public void relay(List<Long> batch) { bulk(batch); }
                public void first(List<Long> rows) { repo.findById(rows.get(0)); }
                public void mixed(List<Long> rows) { bulk(rows); repo.findById(rows.get(0)); }
                public void last(List<Long> other, List<Long> selected) { bulk(selected); }
                public void twice(List<Long> first, List<Long> second) { bulk(first); bulk(second); }
            }
            """;

    public List<Violation> scan(String body) {
        return RuleTests.checkProject(new RepositoryCallInLoopRule(), Map.of("Reader.java", TEMPLATE.formatted(body)));
    }

    public String slice(String index, String update, String end, String body) {
        return """
                for (int offset = 0; offset < ids.size(); offset%s) {
                    List<Long> part = ids.subList(offset, %s);
                    %s
                }
                """.formatted(update, end, body).replace("offset", index);
    }

    @ParameterizedTest
    @ValueSource(strings = {"i", "offset", "chunkIndex", "first"})
    public void onlyTheCallThatReceivesTheCurrentSliceIsBatched(String index) {
        for (String update : List.of("+=16", "=16+offset", "=offset+16")) {
            String safe = slice(index, update, "Math.min(ids.size(), 16 + offset)", "last(ids, part);");
            assertThat(scan(safe)).as(safe).isEmpty();
            String wrong = safe.replace("last(ids, part);", "last(part, ids);");
            assertThat(scan(wrong)).as(wrong).hasSize(1);
            String alsoReadsOne = safe.replace("last(ids, part);", "mixed(part);");
            assertThat(scan(alsoReadsOne)).as(alsoReadsOne).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"repo.findById(part.get(0));", "repo.findAllById(ids);",
            "repo.findAllById(List.of(part.get(0)));", "first(part);", "twice(part, ids);", "twice(ids, part);",
            "relay(part); repo.findById(2L);", "for (Long item : part) { repo.findById(item); }",
            "List<Long> copy=part; copy=ids; repo.findAllById(copy);"})
    public void selectedElementsReassignmentsAndOtherCallsRemainVisible(String call) {
        assertThat(scan(slice("index", "+=16", "Math.min(index+16, ids.size())", call))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.collect.Lists", "org.apache.commons.collections4.ListUtils"})
    public void stableStreamsAndMethodReferencesCarryOnlyWholeBatches(String lists) {
        String partition = lists + ".partition(ids, 16)";
        for (String prefix : List.of("for (List<Long> part : " + partition + ") { %s }",
                partition + ".forEach(part -> { %s });",
                "List<List<Long>> batches = " + partition + "; batches.stream().forEach(part -> { %s });",
                partition + ".parallelStream().sequential().forEachOrdered(part -> { %s });")) {
            String safe = prefix.formatted("List<Long> alias=part; relay(new ArrayList<>(alias));");
            assertThat(scan(safe)).as(prefix).isEmpty();
            assertThat(scan(prefix.formatted("mixed(part);"))).as(prefix).hasSize(1);
            assertThat(scan(prefix.formatted("repo.findAllById(List.of(part.get(0)));"))).as(prefix).hasSize(1);
        }
        assertThat(scan(partition + ".stream().forEach(this::relay);")).isEmpty();
        assertThat(scan(partition + ".stream().forEach(this::first);")).hasSize(1);
        assertThat(scan("List<List<Long>> batches=" + partition + "; batches.stream().forEach(repo::findAllById);"))
                .isEmpty();
        assertThat(scan(partition.replace("16", "1") + ".stream().forEach(repo::findAllById);")).hasSize(1);
        assertThat(scan(partition + ".stream().map(rows -> List.of(rows.get(0))).forEach(repo::findAllById);"))
                .hasSize(1);
    }

    @Test
    public void aForeignPartitionAndASingleRowAreNotEvidenceOfBatching() {
        assertThat(scan("example.Lists.partition(ids,16).forEach(this::bulk);")).hasSize(1);
        assertThat(scan(slice("offset", "+=1", "Math.min(offset+1, ids.size())", "bulk(part);"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"i", "offset", "page", "first"})
    public void capMustReferToTheSizeOfTheSameListAndRespectTheUpdate(String index) {
        String body = """
                int n = ids.size();
                for (int offset=0; offset<n; offset+=16) {
                    int right = 16 + offset;
                    int end = Math.min(right, n);
                    bulk(ids.subList(offset, end));
                }
                """.replace("offset", index);
        assertThat(scan(body)).isEmpty();
        assertThat(scan(body.replace("right, n", "right, " + index + "+1"))).hasSize(1);
        assertThat(scan(body.replace("16 +", "1 +"))).hasSize(1);
        assertThat(scan(body.replace("+=16", "++"))).hasSize(1);
        assertThat(scan(body.replace("+=16", "+=8"))).hasSize(1);
        String indexed = "for (int " + index + "=0; " + index + "<ids.size(); " + index
                + "++) {repo.findById(ids.get(" + index + "));}";
        assertThat(scan(indexed)).hasSize(1);
    }

    @Test
    public void aCopyCapturesTheCurrentRowsWhileAViewFollowsLaterRemovals() {
        String body = """
                for (int i=0; i<ids.size(); i+=16) {
                    List<Long> rows = new ArrayList<>(ids.subList(i, Math.min(i+16, ids.size())));
                    List<Long> saved = List.copyOf(rows);
                    List<Long> alias = rows;
                    alias.clear();
                    repo.findAllById(saved);
                }
                """;
        assertThat(scan(body)).isEmpty();
        assertThat(scan(body.replace("List.copyOf", "Collections.unmodifiableList"))).hasSize(1);
        assertThat(scan(body.replace("List.copyOf(rows)", "rows"))).hasSize(1);
        assertThat(scan(body.replace("alias.clear();", "alias.remove(0);").replace("saved);", "rows);"))).hasSize(1);
        assertThat(scan(body.replace("alias.clear();", "").replace("saved);", "rows); rows.clear();"))).isEmpty();
    }

    @Test
    public void adviceSeparatesOneOperationPerBatchFromAQueryForEachId() {
        String body = slice("i", "+=16", "Math.min(i+16, ids.size())",
                "repo.findById(part.get(0)); for (Long id : part) { repo.findById(id); }");
        assertThat(scan(body)).extracting(Violation::message).anyMatch(text -> text.contains("запросов на пакет"))
                .anyMatch(text -> text.contains("N+1"));
    }
}
