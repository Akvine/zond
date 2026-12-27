package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MongoAggregationLimitRule;
import ru.akvine.zond.rules.logical.MongoArraySizeFilterRule;
import ru.akvine.zond.rules.logical.MongoInvalidUpdateDocumentRule;
import ru.akvine.zond.rules.logical.MongoMembershipFilterRule;
import ru.akvine.zond.rules.logical.MongoMixedProjectionRule;
import ru.akvine.zond.rules.logical.MongoPartialSparseIndexRule;
import ru.akvine.zond.rules.logical.MongoProjectionCollisionRule;
import ru.akvine.zond.rules.logical.MongoSortDirectionRule;
import ru.akvine.zond.rules.logical.MongoTerminalStageRule;
import ru.akvine.zond.rules.logical.MongoTtlIndexKeysRule;
import ru.akvine.zond.rules.logical.MongoUniqueHashedIndexRule;
import ru.akvine.zond.rules.logical.MongoUpdateStageRule;
import ru.akvine.zond.rules.performance.MongoUnboundedLimitRule;
import ru.akvine.zond.rules.performance.MongoHintSortOrderRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class MongoSpringAndScriptPrecisionTest {
    private static final String SHELL = "@@src/main/resources/init.mongo.js\n";
    private static final String REPOSITORY = """
            import org.springframework.data.mongodb.repository.*;
            interface Orders extends MongoRepository<Order, Long> {
                %s
                List<Order> select(List<String> states);
            }
            """;

    @Test
    public void preservesKnownArgumentsWhenOtherValuesAreBoundLater() {
        String query = """
                @Query(value="{name:{$in:?0},status:{$size:-3}}",
                       fields="{name:1,cost:0}", sort="{updatedAt:2}")
                """;
        ScanContext context = sample(REPOSITORY.formatted(query));
        assertThat(new MongoMembershipFilterRule().checkContext(context)).isEmpty();
        assertThat(new MongoArraySizeFilterRule().checkContext(context)).hasSize(1);
        assertThat(new MongoMixedProjectionRule().checkContext(context)).hasSize(1);
        assertThat(new MongoSortDirectionRule().checkContext(context)).hasSize(1);
        ScanContext dynamic = sample(REPOSITORY.formatted(query.replace("-3", "?1")));
        assertThat(new MongoArraySizeFilterRule().checkContext(dynamic)).isEmpty();
    }

    @Test
    public void respectsSpringIdAndFieldRenamesAcrossSourceFiles() {
        String model = """
                @@Order.java
                import org.springframework.data.annotation.Id;
                import org.springframework.data.mongodb.core.mapping.Field;
                class Order {
                    @Id String key;
                    @Field("address") Contact destination;
                    String id;
                }
                """;
        String lookup = model + "@@Orders.java\n" + REPOSITORY.formatted("@Query(fields=\"{name:1,key:0}\")");
        MongoMixedProjectionRule mixed = new MongoMixedProjectionRule();
        assertThat(mixed.checkContext(sample(lookup))).isEmpty();
        assertThat(mixed.checkContext(sample(lookup.replace("key:0", "id:0")))).hasSize(1);
        String projection = lookup.replace("name:1,key:0", "destination:1,'address.city':1");
        assertThat(new MongoProjectionCollisionRule().checkContext(sample(projection))).hasSize(1);
    }

    @Test
    public void skipsOtherQueryAnnotationsAndSpel() {
        String bad = "@Query(\"{name:{$in:4}}\")";
        String jpa = REPOSITORY.formatted(bad).replace("mongodb.repository.*", "jpa.repository.Query");
        MongoMembershipFilterRule rule = new MongoMembershipFilterRule();
        assertThat(rule.checkContext(sample(jpa))).isEmpty();
        assertThat(rule.checkContext(sample(REPOSITORY.formatted(bad)))).hasSize(1);
        assertThat(rule.checkContext(sample(REPOSITORY.formatted(bad.replace("4", "?#{[0]}"))))).isEmpty();
        String mixed = "import org.springframework.data.mongodb.repository.MongoRepository; "
                + "import org.springframework.data.jpa.repository.Query; interface Other { " + bad + " void find(); }";
        assertThat(rule.checkContext(sample(mixed))).isEmpty();
    }

    @Test
    public void stagesAreReportedAtTheResponsibleLiteral() {
        ScanContext context = sample("""
                import org.springframework.data.mongodb.repository.*;
                interface Items {
                    @Aggregation(pipeline = {
                        "{$match:{sku:?0}}",
                        "{$limit:0}",
                        "{$out:'result'}",
                        "{$skip:1}"})
                    List<Item> report(String sku);

                    @Update(pipeline = {"{$match:{price:1}}"})
                    void updatePrice();
                }
                """);
        assertThat(new MongoAggregationLimitRule().checkContext(context)).extracting(Violation::line).containsExactly(5);
        assertThat(new MongoTerminalStageRule().checkContext(context)).extracting(Violation::line).containsExactly(6);
        assertThat(new MongoUpdateStageRule().checkContext(context)).extracting(Violation::line).containsExactly(10);
    }

    @Test
    public void supportsIndexDefinitionsAndNestedAnnotations() {
        ScanContext context = sample("""
                import org.springframework.data.mongodb.core.index.*;
                @CompoundIndexes({@CompoundIndex(def = "{tag:'hashed'}", unique = true)})
                class Event {
                    @Indexed(sparse = true, partialFilter = "{age:{$exists:true}}")
                    Integer age;
                }
                """);
        assertThat(new MongoUniqueHashedIndexRule().checkContext(context)).hasSize(1);
        assertThat(new MongoPartialSparseIndexRule().checkContext(context)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"init.mongo.js", "local.mongosh", "test.mongosh.js", "create.mongodb",
            "playground.mongodb.js", "docker-entrypoint-initdb.d/index.js", "mongo-init/init.js"})
    public void recognizesMongoScriptsButLeavesOtherJavascriptAlone(String name) {
        assertThat(TextFileType.isCandidate(Path.of(name))).isTrue();
        assertThat(TextFileType.of(Path.of(name), List.of())).contains(TextFileType.MONGODB);
        assertThat(TextFileType.isCandidate(Path.of("src/main/js/application.js"))).isFalse();
        assertThat(TextFileType.of(Path.of("app.js"), List.of("db.items.find()"))).isEmpty();
    }

    @Test
    public void ignoresStringsCommentsAndDynamicArguments() {
        ScanContext context = sample(SHELL + """
                // db.bills.find({}, {name:1, total:0})
                /* db.bills.find()
                     .sort({time:2}); */
                const sample = 'db.bills.find().sort({time:3});';
                const pattern = /db.bills.find().sort/;
                service.db.bills.find().sort({time:0});
                db.bills.find({name: new RegExp(input)}).sort({time:order});
                db.getSiblingDB('billing').getCollection('bills')
                   .find({name: ')//'}, {name:1, total:0})
                   .sort({time:0}).limit(0).toArray();
                """);
        assertThat(new MongoMixedProjectionRule().checkContext(context)).extracting(Violation::line).containsExactly(9);
        assertThat(new MongoSortDirectionRule().checkContext(context)).extracting(Violation::line).containsExactly(10);
        assertThat(new MongoUnboundedLimitRule().checkContext(context)).extracting(Violation::line).containsExactly(10);
    }

    @Test
    public void legacyUpdateAndIndexCommandsHaveTheirOwnContracts() {
        ScanContext context = sample(SHELL + """
                db.invoices.update({id:1}, {name:'new'});
                db.invoices.updateOne({id:1}, {name:'new'});
                db['invoices'].ensureIndex({name:'hashed'}, {unique:true});
                db.invoices.createIndex({expires:1, user:1}, {expireAfterSeconds:0});
                db.invoices.aggregate([
                    {$project:{name:1,cost:0}},
                    {$sort:{cost:1}}
                ]);
                """);
        assertThat(new MongoInvalidUpdateDocumentRule().checkContext(context))
                .extracting(Violation::line).containsExactly(2);
        assertThat(new MongoUniqueHashedIndexRule().checkContext(context)).hasSize(1);
        assertThat(new MongoTtlIndexKeysRule().checkContext(context)).hasSize(1);
        assertThat(new MongoMixedProjectionRule().checkContext(context)).hasSize(1);
    }

    @Test
    public void explicitHintAccountsForEqualityRangeAndWholeIndexReversal() {
        String prefix = "db.bills.find({client:1,amount:{$gte:10}}).sort({date:-1}).hint(";
        MongoHintSortOrderRule rule = new MongoHintSortOrderRule();
        assertThat(rule.checkContext(sample(SHELL + prefix + "{client:1,amount:1,date:-1})"))).hasSize(1);
        assertThat(rule.checkContext(sample(SHELL + prefix + "{client:1,date:-1,amount:1})"))).isEmpty();
        assertThat(rule.checkContext(sample(SHELL + prefix + "{client:1,date:1,amount:1})"))).isEmpty();
        assertThat(rule.checkContext(sample(SHELL
                + "db.bills.find().sort({date:1,cost:-1}).hint({date:-1,cost:1})"))).isEmpty();
        assertThat(rule.checkContext(sample(SHELL
                + "db.bills.find().sort({date:1,cost:1}).hint({date:-1,cost:1})"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "find().sort({date:-1})",
            "find().sort({date:-1}).hint('orders_by_date')",
            "find().sort({date:-1}).hint({'$natural':1})",
            "find().sort({date:-1}).hint({client:'hashed'})",
            "find({client:{$in:[1,2]}}).sort({date:-1}).hint({client:1,date:1})",
            "find().sort({date:1}).hint({key:1}).hint({date:1})",
            "find().sort({date:1}).hint({key:1}).explain()",
            "find().sort({date:1}).hint({key:1}).collation({locale:'fr'})"
    })
    public void unknownIndexOrAlternativeAccessPlansDoNotBecomeWarnings(String cursor) {
        assertThat(new MongoHintSortOrderRule().checkContext(sample(SHELL + "db.orders." + cursor))).isEmpty();
    }

    @Test
    public void avoidsRemovingEqualityWhenTheIndexIsForcedWithoutALeadingBound() {
        String java = """
                import com.mongodb.client.MongoCollection;
                import com.mongodb.client.model.*;
                import org.bson.Document;
                class Store {
                    public Object query(MongoCollection<Document> orders) {
                        return orders.find(Filters.eq("client", 1))
                                .hint(Indexes.ascending("time", "amount", "client"))
                                .sort(Sorts.ascending("client", "time"));
                    }
                }
                """;
        MongoHintSortOrderRule rule = new MongoHintSortOrderRule();
        assertThat(rule.checkContext(sample(java))).hasSize(1);
        assertThat(rule.checkContext(sample(java.replace("\"time\", \"amount\", \"client\"",
                "\"client\", \"time\", \"amount\"")))).isEmpty();
        assertThat(rule.checkContext(sample(java.replace("Filters.eq(\"client\", 1)", "runtimeFilter()")))).isEmpty();
    }
}
