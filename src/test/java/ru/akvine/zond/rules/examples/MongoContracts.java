package ru.akvine.zond.rules.examples;


import java.util.List;
import java.util.Map;

public final class MongoContracts {
    private MongoContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                query(1130,
                        "find().projection(Projections.fields(Projections.include(\"name\"), Projections.exclude(\"price\")))",
                        "find().projection(Projections.fields(Projections.include(\"name\"), Projections.excludeId()))"),
                query(1131,
                        "find().projection(Projections.include(\"customer\",\"customer.id\"))",
                        "find().projection(Projections.include(\"customer.name\",\"customer.id\"))"),
                query(1132,
                        "find().projection(Projections.include(\"user..zip\"))",
                        "find().projection(Projections.include(\"user.zip\"))"),
                query(1133,
                        "find().sort(new Document(\"total\",0))",
                        "find().sort(new Document(\"total\",-1))"),
                stage(1134,
                        "{$project:{}}",
                        "{$project:{name:1}}"),
                index(1135, compound(33), compound(32)),
                query(1136,
                        "aggregate(List.of(Aggregates.limit(0)))",
                        "aggregate(List.of(Aggregates.limit(1)))"),
                query(1137,
                        "aggregate(List.of(Aggregates.skip(-1)))",
                        "aggregate(List.of(Aggregates.skip(0)))"),
                stage(1138,
                        "{$match:{paid:true},$limit:5}",
                        "{$match:{paid:true}}"),
                stage(1139,
                        "{$limti:2}",
                        "{$limit:2}"),
                stage(1140,
                        "{$group:{n:{$sum:1}}}",
                        "{$group:{_id:null,n:{$sum:1}}}"),
                stage(1141,
                        "{$group:{_id:'$sku',n:1}}",
                        "{$group:{_id:'$sku',n:{$sum:1}}}"),
                query(1142,
                        "aggregate(List.of(Aggregates.count(\"pay.total\")))",
                        "aggregate(List.of(Aggregates.count(\"total\")))"),
                query(1143,
                        "aggregate(List.of(Aggregates.unwind(\"lines\")))",
                        "aggregate(List.of(Aggregates.unwind(\"$lines\")))"),
                query(1144,
                        "aggregate(List.of(Aggregates.out(\"daily\"), Aggregates.limit(5)))",
                        "aggregate(List.of(Aggregates.limit(5), Aggregates.out(\"daily\")))"),
                update(1145,
                        "{name:'Ada'}",
                        "{$set:{name:'Ada'}}"),
                query(1146,
                        "replaceOne(Filters.eq(1), Document.parse(\"{$set:{paid:true}}\"))",
                        "replaceOne(Filters.eq(1), Document.parse(\"{paid:true}\"))"),
                query(1147,
                        "updateOne(Filters.eq(2),Updates.set(\"_id\",3))",
                        "updateOne(Filters.eq(2),Updates.set(\"_id\",2))"),
                update(1148,
                        "{$rename:{buyer:'buyer'}}",
                        "{$rename:{buyer:'customer'}}"),
                update(1149,
                        "{$inc:{price:'2'}}",
                        "{$inc:{price:2}}"),
                update(1150,
                        "{$sett:{sku:42}}",
                        "{$set:{sku:42}}"),
                update(1151,
                        "{$set:{buyer:{}},$unset:{'buyer.city':''}}",
                        "{$set:{'buyer.zip':1},$unset:{'buyer.city':''}}"),
                update(1152,
                        "{$currentDate:{stamp:{$type:'time'}}}",
                        "{$currentDate:{stamp:{$type:'date'}}}"),
                query(1153,
                        "updateMany(Filters.eq(1), Updates.set(\"lines.$[item].active\",true))",
                        "updateMany(Filters.eq(1), Updates.set(\"lines.$[item].active\",true), new UpdateOptions().arrayFilters(List.of(Filters.eq(\"item.sku\",2))))"),
                query(1154,
                        "updateOne(Filters.eq(1), List.of(Aggregates.limit(1)))",
                        "updateOne(Filters.eq(1), List.of(new Document(\"$set\",new Document(\"ok\",1))))"),
                filter(1155,
                        "{$or:[]}",
                        "{$or:[{active:true},{paid:true}]}"),
                filter(1156,
                        "{state:{$in:'new'}}",
                        "{state:{$in:['new']}}"),
                filter(1157,
                        "{items:{$size:-1}}",
                        "{items:{$size:0}}"),
                filter(1158,
                        "{code:{$regex:123}}",
                        "{code:{$regex:'123'}}"),
                filter(1159,
                        "{name:{$type:'text'}}",
                        "{name:{$type:'string'}}"),
                filter(1160,
                        "{amount:{$not:40}}",
                        "{amount:{$not:{$gt:40}}}"),
                filter(1161,
                        "{amount:{$gtee:40}}",
                        "{amount:{$gte:40}}"),
                index(1162,
                        "new Document(\"name\",\"ascending\")",
                        "Indexes.ascending(\"name\")"),
                index(1163,
                        "Indexes.ascending(\"city\"), new IndexOptions().sparse(true).partialFilterExpression(Filters.exists(\"city\"))",
                        "Indexes.ascending(\"city\"), new IndexOptions().partialFilterExpression(Filters.exists(\"city\"))"),
                index(1164,
                        "Indexes.ascending(\"time\",\"user\"), new IndexOptions().expireAfter(1L,TimeUnit.DAYS)",
                        "Indexes.ascending(\"time\"), new IndexOptions().expireAfter(1L,TimeUnit.DAYS)"),
                index(1165,
                        "Indexes.ascending(\"time\"), new IndexOptions().expireAfter(30000L,TimeUnit.DAYS)",
                        "Indexes.ascending(\"time\"), new IndexOptions().expireAfter(30L,TimeUnit.DAYS)"),
                index(1166,
                        "Indexes.hashed(\"sku\"), new IndexOptions().unique(true)",
                        "Indexes.ascending(\"sku\"), new IndexOptions().unique(true)"),
                index(1167,
                        "Indexes.compoundIndex(Indexes.hashed(\"a\"),Indexes.hashed(\"b\"))",
                        "Indexes.compoundIndex(Indexes.hashed(\"a\"),Indexes.ascending(\"b\"))"),
                query(1168,
                        "updateOne(Filters.eq(1),Updates.setOnInsert(\"created\",true))",
                        "updateOne(Filters.eq(1),Updates.setOnInsert(\"created\",true),new UpdateOptions().upsert(true))"),
                query(1169,
                        "find().skip(-1).first()",
                        "find().skip(0).first()"),
                query(1170,
                        "find().limit(0).into(new java.util.ArrayList<>())",
                        "find().limit(20).into(new java.util.ArrayList<>())"),
                stage(1171,
                        "{$project:{'items.$':1}}",
                        "{$project:{items:1}}"),
                stage(1172,
                        "{$project:{items:{$slice:2}}}",
                        "{$project:{items:{$slice:['$items',2]}}}"),
                stage(1173,
                        "{$group:{_id:null,'sum.total':{$sum:1}}}",
                        "{$group:{_id:null,total:{$sum:1}}}"),
                update(1174,
                        "{$push:{tags:{$each:'new'}}}",
                        "{$push:{tags:{$each:['new']}}}"),
                update(1175,
                        "{$bit:{flags:{add:3}}}",
                        "{$bit:{flags:{or:3}}}"),
                stage(1176,
                        "{$facet:{counts:[{$out:'daily'}]}}",
                        "{$facet:{counts:[{$count:'daily'}]}}"),
                stage(1177,
                        "{$sample:{size:-1}}",
                        "{$sample:{size:20}}"),
                stage(1178,
                        "{$replaceRoot:{root:'$customer'}}",
                        "{$replaceRoot:{newRoot:'$customer'}}"),
                filter(1179,
                        "{$in:[1,2]}",
                        "{id:{$in:[1,2]}}"),
                filter(1180,
                        "{qty:{$mod:[0,1]}}",
                        "{qty:{$mod:[2,1]}}"),
                filter(1181,
                        "{items:{$elemMatch:1}}",
                        "{items:{$elemMatch:{qty:1}}}"),
                index(1182,
                        "Indexes.ascending(\"$**\"), new IndexOptions().unique(true)",
                        "Indexes.ascending(\"$**\")"),
                index(1183,
                        "Indexes.compoundIndex(Indexes.hashed(\"sku\"),Indexes.text(\"name\"))",
                        "Indexes.compoundIndex(Indexes.ascending(\"sku\"),Indexes.text(\"name\"))"),
                query(1184,
                        "find(Filters.eq(\"client\",1)).sort(Sorts.descending(\"date\")).hint(Indexes.ascending(\"client\",\"cost\",\"date\"))",
                        "find(Filters.eq(\"client\",1)).sort(Sorts.descending(\"date\")).hint(Indexes.ascending(\"client\",\"date\",\"cost\"))"));
    }

    private static RuleExample query(int number, String original, String corrected) {
        String template = """
                package orders;
                import com.mongodb.client.MongoCollection;
                import com.mongodb.client.model.*;
                import org.bson.Document;
                import java.util.List;
                import java.util.concurrent.TimeUnit;
                public class Storage {
                    public Object read(MongoCollection<Document> orders) {
                        return orders.%s;
                    }
                }
                """;
        String file = "src/main/java/orders/Storage.java";
        return new RuleExample(number, Map.of(file, template.formatted(original)),
                Map.of(file, template.formatted(corrected)));
    }

    private static RuleExample stage(int number, String original, String corrected) {
        String pipeline = "aggregate(List.of(Document.parse(\"%s\")))";
        return query(number, pipeline.formatted(original), pipeline.formatted(corrected));
    }

    private static RuleExample update(int number, String original, String corrected) {
        String operation = "updateOne(Filters.eq(1), Document.parse(\"%s\"))";
        return query(number, operation.formatted(original), operation.formatted(corrected));
    }

    private static RuleExample filter(int number, String original, String corrected) {
        String lookup = "find(Document.parse(\"%s\"))";
        return query(number, lookup.formatted(original), lookup.formatted(corrected));
    }

    private static RuleExample index(int number, String original, String corrected) {
        return query(number, "createIndex(" + original + ")", "createIndex(" + corrected + ")");
    }

    private static String compound(int count) {
        String fields = java.util.stream.IntStream.range(0, count).mapToObj(index -> "\"part" + index + "\"")
                .collect(java.util.stream.Collectors.joining(", "));
        return "Indexes.ascending(" + fields + ")";
    }
}
