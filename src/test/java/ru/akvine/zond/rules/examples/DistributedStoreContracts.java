package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class DistributedStoreContracts {
    private DistributedStoreContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(1267, """
                        import io.lettuce.core.cluster.api.sync.RedisAdvancedClusterCommands;
                        class Stores {
                            public void move(RedisAdvancedClusterCommands<String, String> store) {
                                store.rename("{pending}:42", "{paid}:42");
                            }
                        }
                        """,
                        "\"{pending}:42\", \"{paid}:42\"", "\"pending:{42}\", \"paid:{42}\""),
                change(1268, """
                        import com.hazelcast.map.IMap;
                        import java.util.List;
                        class Cart {
                            IMap<String, List<String>> carts;
                            public void add() {
                                List<String> cart = carts.get("id");
                                cart.add("item");
                            }
                        }
                        """,
                        "cart.add(\"item\");",
                        """
                        cart.add("item");
                                carts.put("id", cart);
                        """),
                change(1269, """
                        import com.hazelcast.map.EntryProcessor;
                        import java.util.List;
                        class Cart {
                            public EntryProcessor<String, List<String>, Void> add() {
                                return entry -> {
                                    List<String> cart = entry.getValue();
                                    cart.add("item");
                                    return null;
                                };
                            }
                        }
                        """,
                        "return null;",
                        """
                        entry.setValue(cart);
                                    return null;
                        """),
                change(1270, """
                        import com.hazelcast.map.IMap;
                        class Stores {
                            public void update(IMap<String, String> prices) { prices.put("id", null); }
                        }
                        """,
                        "prices.put(\"id\", null)", "prices.delete(\"id\")"),
                change(1271, """
                        import com.hazelcast.config.MapConfig;
                        class Stores {
                            public MapConfig config() {
                                return new MapConfig("data").setBackupCount(3).setAsyncBackupCount(4);
                            }
                        }
                        """,
                        "setAsyncBackupCount(4)", "setAsyncBackupCount(3)"),
                change(1272, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.from(9999).size(10));
                            }
                        }
                        """,
                        ".from(9999).size(10)", ".from(9990).size(10)"),
                change(1273, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.from(-1));
                            }
                        }
                        """,
                        ".from(-1)", ".from(0)"),
                change(1274, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.from(4).sort(s -> s.field(f -> f.field("id"))).searchAfter(3L));
                            }
                        }
                        """,
                        ".from(4).sort(s -> s.field(f -> f.field(\"id\"))).searchAfter(3L)",
                        ".from(0).sort(s -> s.field(f -> f.field(\"id\"))).searchAfter(3L)"),
                change(1275, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.scroll(t -> t.time("1m")).size(0));
                            }
                        }
                        """,
                        ".scroll(t -> t.time(\"1m\")).size(0)", ".scroll(t -> t.time(\"1m\")).size(100)"),
                change(1276, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.index("orders").pit(p -> p.id("session")));
                            }
                        }
                        """,
                        ".index(\"orders\").pit(p -> p.id(\"session\"))", ".pit(p -> p.id(\"session\"))"),
                change(1277, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.sort(s -> s.field(f -> f.field("time"))).searchAfter(1L, 3L));
                            }
                        }
                        """,
                        ".sort(s -> s.field(f -> f.field(\"time\"))).searchAfter(1L, 3L)",
                        ".sort(s -> s.field(f -> f.field(\"time\"))).searchAfter(1L)"),
                change(1278, """
                        import co.elastic.clients.elasticsearch.core.SearchRequest;
                        class Search {
                            public SearchRequest page() {
                                return SearchRequest.of(q -> q.slice(s -> s.id("0").max(2)));
                            }
                        }
                        """,
                        ".slice(s -> s.id(\"0\").max(2))", ".slice(s -> s.id(\"0\").max(2)).scroll(t -> t.time(\"1m\"))"));
    }
}
