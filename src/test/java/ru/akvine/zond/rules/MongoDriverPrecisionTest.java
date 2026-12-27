package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.DuplicateKey;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.rules.logical.MongoAggregationLimitRule;
import ru.akvine.zond.rules.logical.MongoArrayFilterBindingRule;
import ru.akvine.zond.rules.logical.MongoEmptyStageBodyRule;
import ru.akvine.zond.rules.logical.MongoIgnoredSkipRule;
import ru.akvine.zond.rules.logical.MongoImmutableIdentityRule;
import ru.akvine.zond.rules.logical.MongoInsertOnlyUpdateRule;
import ru.akvine.zond.rules.logical.MongoMixedProjectionRule;
import ru.akvine.zond.rules.logical.MongoNestedStageRule;
import ru.akvine.zond.rules.logical.MongoProjectionCollisionRule;
import ru.akvine.zond.rules.logical.MongoSortDirectionRule;
import ru.akvine.zond.rules.logical.MongoTtlRangeRule;
import ru.akvine.zond.rules.logical.MongoUniqueHashedIndexRule;
import ru.akvine.zond.rules.logical.MongoUpdatePathConflictRule;
import ru.akvine.zond.rules.performance.MongoUnboundedLimitRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MongoDriverPrecisionTest {
    private static final String JAVA = """
            package shop;
            import com.mongodb.client.*;
            import com.mongodb.client.model.*;
            import static com.mongodb.client.model.Filters.eq;
            import org.bson.*;
            import org.bson.conversions.Bson;
            import java.util.*;
            import java.util.concurrent.TimeUnit;
            class Store {
                public Object execute(MongoCollection<Document> orders, ClientSession session,
                                      MongoDatabase db, String key, boolean flag, UpdateOptions settings) {
                    %s
                }
            }
            """;

    private ScanContext code(String body) {
        return source(JAVA.formatted(body));
    }

    private ScanContext source(String text) {
        return new ScanContext(Path.of("."), RuleTests.project(Map.of("Store.java", text)), List.of(), List.of());
    }

    @Test
    public void nestedProjectionAndDottedProjectionOccupyOnlyTheirLeafPaths() {
        String query = "return orders.find().projection(Document.parse(\"{address:{zip:1},'address.city':1}\")).first();";
        assertThat(new MongoProjectionCollisionRule().checkContext(code(query))).isEmpty();
        assertThat(new MongoProjectionCollisionRule().checkContext(code(query.replace("city", "zip")))).hasSize(1);
        assertThat(new MongoProjectionCollisionRule().checkContext(code(query.replace("city", "zip.country")))).hasSize(1);
        assertThat(new MongoMixedProjectionRule().checkContext(code(query.replace("zip:1", "zip:0")))).hasSize(1);
        assertThat(new MongoEmptyStageBodyRule().checkContext(code(query.replace("zip:1", "")))).hasSize(1);
    }

    @Test
    public void lastChangeThroughAliasWinsUntilAConditionalOrUnknownWrite() {
        String write = """
                Document doc = new Document("buyer", 1);
                Document copy = doc;
                copy.append("buyer.id", 1);
                %s
                return orders.find().projection(doc);
                """;
        MongoProjectionCollisionRule rule = new MongoProjectionCollisionRule();
        assertThat(rule.checkContext(code(write.formatted("")))).hasSize(1);
        assertThat(rule.checkContext(code(write.formatted("doc.clear();")))).isEmpty();
        assertThat(rule.checkContext(code(write.formatted("copy.remove(\"buyer\");")))).isEmpty();
        assertThat(rule.checkContext(code(write.formatted("if (flag) { copy.clear(); }")))).isEmpty();
        assertThat(rule.checkContext(code(write.formatted("customize(copy);")))).isEmpty();
        assertThat(rule.checkContext(code(write.formatted("doc.put(key, 0);")))).isEmpty();
    }

    @Test
    public void sessionAndQualifiedDatabaseSelectTheRightOverload() {
        String query = """
                Bson update = Updates.combine(Updates.set("a", 1), Updates.inc("a.count", 1));
                return db.getCollection("orders").updateOne(session, eq(1), update);
                """;
        assertThat(new MongoUpdatePathConflictRule().checkContext(code(query))).hasSize(1);
        assertThat(new MongoUpdatePathConflictRule().checkContext(code(query.replace("a.count", "aa.count")))).isEmpty();
        assertThat(new MongoImmutableIdentityRule().checkContext(code(
                "return orders.replaceOne(session, eq(1), new Document(\"_id\", 2));"))).hasSize(1);
    }

    @Test
    public void usesTheFinalStateOfOptionsAndChecksBothUnitsAndBounds() {
        String expires = "return orders.createIndex(Indexes.ascending(\"dt\"), new IndexOptions()"
                + ".expireAfter(%sL, TimeUnit.%s));";
        MongoTtlRangeRule rule = new MongoTtlRangeRule();
        assertThat(rule.checkContext(code(expires.formatted("2147483648", "SECONDS")))).hasSize(1);
        assertThat(rule.checkContext(code(expires.formatted("2147483647", "SECONDS")))).isEmpty();
        assertThat(rule.checkContext(code(expires.formatted("-2", "MILLISECONDS")))).isEmpty();
        assertThat(rule.checkContext(code(expires.formatted("30000", "DAYS")))).hasSize(1);
        String create = """
                IndexOptions options = new IndexOptions().unique(true);
                options.unique(false);
                return orders.createIndex(Indexes.hashed("city"), options);
                """;
        assertThat(new MongoUniqueHashedIndexRule().checkContext(code(create))).isEmpty();
        assertThat(new MongoUniqueHashedIndexRule().checkContext(code(create.replace("false", "true")))).hasSize(1);
    }

    @Test
    public void positionalUpdateResolvesLogicalFiltersAndIgnoresUnknownOptions() {
        String update = """
                Bson selector = Filters.or(eq("line.qty", 1), eq("line.qty", 2));
                return orders.updateMany(eq(1), Updates.set("items.$[line].paid", true),
                        new UpdateOptions().arrayFilters(List.of(selector)));
                """;
        MongoArrayFilterBindingRule rule = new MongoArrayFilterBindingRule();
        assertThat(rule.checkContext(code(update))).isEmpty();
        assertThat(rule.checkContext(code(update.replace("line.qty", "item.qty")))).hasSize(1);
        assertThat(rule.checkContext(code(update.replaceFirst("line.qty", "item.qty")))).hasSize(1);
        assertThat(rule.checkContext(code(update.replace("new UpdateOptions().arrayFilters(List.of(selector))",
                "settings")))).isEmpty();
        assertThat(new MongoInsertOnlyUpdateRule().checkContext(code(
                "return orders.updateOne(eq(1), Updates.setOnInsert(\"date\", 1), settings);"))).isEmpty();
    }

    @Test
    public void nestedStagesAndOverwriteRespectTheirContext() {
        String lookup = "return orders.aggregate(List.of(Document.parse("
                + "\"{$lookup:{from:'lines',pipeline:[{$out:'fees'}],as:'rows'}}\")));";
        assertThat(new MongoNestedStageRule().checkContext(code(lookup))).hasSize(1);
        assertThat(new MongoNestedStageRule().checkContext(code(lookup.replace("$out:'fees'", "$limit:5")))).isEmpty();
        assertThat(new MongoAggregationLimitRule().checkContext(code(lookup.replace("$out:'fees'", "$limit:0"))))
                .hasSize(1);
        assertThat(new MongoIgnoredSkipRule().checkContext(code("return orders.find().skip(-2).skip(1);"))).isEmpty();
        assertThat(new MongoIgnoredSkipRule().checkContext(code("return orders.find().skip(0).skip(-2);"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit(0).first()", "limit(-1).into(new ArrayList<>())",
            "limit(0).limit(10).into(new ArrayList<>())", "limit(0).iterator()", "limit(0)"})
    public void zeroCursorLimitIsNotByItselfAnError(String operation) {
        assertThat(new MongoUnboundedLimitRule().checkContext(code("return orders.find()." + operation + ";"))).isEmpty();
    }

    @Test
    public void ignoresCustomClassesAndUnresolvedDocuments() {
        String target = "return orders.find().sort(new Document(\"price\", 0));";
        MongoSortDirectionRule rule = new MongoSortDirectionRule();
        assertThat(rule.checkContext(code(target))).hasSize(1);
        assertThat(rule.checkContext(source(JAVA.formatted(target).replace("MongoCollection<Document>",
                "custom.MongoCollection<Document>")))).isEmpty();
        assertThat(rule.checkContext(source(JAVA.formatted(target).replace("class Store",
                "class MongoCollection<T> {} class Store")))).isEmpty();
        assertThat(rule.checkContext(source(JAVA.formatted(target).replace("org.bson.*", "shop.Document")))).isEmpty();
        assertThat(rule.checkContext(code(target.replace("0", "getDirection()")))).isEmpty();
    }

    @Test
    public void relaxedDocumentLiteralsStaySeparateFromJsonAndNeverEvaluateFunctions() {
        String literal = "{code: {$in: ['ready']}}";
        List<DuplicateKey> duplicates = new ArrayList<>();
        assertThat(JsonDocument.mongo(literal)).isPresent();
        assertThat(JsonDocument.parse(List.of(literal), duplicates)).isEmpty();
        assertThat(JsonDocument.mongo("{name:1,name:0}")).isEmpty();
        assertThat(JsonDocument.mongo("{code:Date.now()}")).isEmpty();
        assertThat(JsonDocument.mongo("{code:1} other")).isEmpty();
        assertThat(JsonDocument.mongo("[".repeat(500) + "]".repeat(500))).isEmpty();
    }
}
