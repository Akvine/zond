package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.HazelcastBackupCountRule;
import ru.akvine.zond.rules.logical.HazelcastNullEntryRule;
import ru.akvine.zond.rules.logical.LostEntryProcessorChangeRule;
import ru.akvine.zond.rules.logical.LostHazelcastMapChangeRule;
import ru.akvine.zond.rules.logical.RedisClusterSlotMismatchRule;
import ru.akvine.zond.rules.support.nosql.RedisSlots;

import static org.assertj.core.api.Assertions.assertThat;

public class DistributedMapPrecisionTest {
    private static final String STORE = """
            import io.lettuce.core.cluster.api.sync.RedisAdvancedClusterCommands;
            class Orders {
                RedisAdvancedClusterCommands<String, String> client;
                private static final String KEY = "job:a";
                public void rename(String id) { %s }
            }
            """;
    private static final String MAP = """
            import com.hazelcast.map.IMap;
            import java.util.List;
            class Orders {
                IMap<String, List<String>> prices;
                public void total() { %s }
            }
            """;

    @Test
    public void usesRedisSlotsIncludingEmptyOrNestedTags() {
        assertThat(RedisSlots.slot("123456789")).isEqualTo(12739);
        assertThat(RedisSlots.slot("job:a")).isEqualTo(12700);
        assertThat(RedisSlots.slot("job:b")).isEqualTo(511);
        assertThat(RedisSlots.slot("{заказ}:value")).isEqualTo(RedisSlots.slot("заказ"));
        assertThat(RedisSlots.slot("a{one}{two}")).isEqualTo(RedisSlots.slot("one"));
        assertThat(RedisSlots.slot("a{}{two}")).isNotEqualTo(RedisSlots.slot("two"));
        assertThat(RedisSlots.slot("{{one}}")).isEqualTo(RedisSlots.slot("{one"));
    }

    @Test
    public void distinguishesAtomicCommandsAndClientSideFanOut() {
        RedisClusterSlotMismatchRule rule = new RedisClusterSlotMismatchRule();
        String move = STORE.formatted("client.rename(KEY, \"job:b\");");
        assertThat(RuleTests.check(rule, move)).hasSize(1);
        assertThat(RuleTests.check(rule, STORE.formatted("client.smove(\"{a}\", \"a\", \"job:b\");"))).isEmpty();
        assertThat(RuleTests.check(rule, STORE.formatted("client.sdiff(\"{a}\", \"a\", \"job:b\");"))).hasSize(1);
        assertThat(RuleTests.check(rule, STORE.formatted("client.rename(KEY, id);"))).isEmpty();
        assertThat(RuleTests.check(rule, move.replace("rename(KEY", "mget(KEY"))).isEmpty();
        assertThat(RuleTests.check(rule, move.replace("rename(KEY", "del(KEY"))).isEmpty();
        assertThat(RuleTests.check(rule, move.replace("io.lettuce.core.cluster.api.sync", "local"))).isEmpty();
    }

    @Test
    public void requiresAChangeDiscardedOnEveryPath() {
        LostHazelcastMapChangeRule rule = new LostHazelcastMapChangeRule();
        String change = "List<String> copy = prices.get(\"a\"); if (copy != null) { copy.clear(); }";
        assertThat(RuleTests.check(rule, MAP.formatted(change))).hasSize(1);
        assertThat(RuleTests.check(rule, MAP.formatted(change + " prices.put(\"a\", copy);"))).isEmpty();
        assertThat(RuleTests.check(rule, MAP.formatted(change + " view(copy);"))).isEmpty();
        assertThat(RuleTests.check(rule, MAP.formatted(change + " if (copy.isEmpty()) { return; }"))).isEmpty();
        assertThat(RuleTests.check(rule, MAP.formatted("prices.get(\"a\").add(\"b\");"))).hasSize(1);
        assertThat(RuleTests.check(rule, MAP.formatted(change).replace("com.hazelcast.map", "custom"))).isEmpty();
    }

    @Test
    public void distinguishesEntryProcessorFromLocalEntry() {
        LostEntryProcessorChangeRule rule = new LostEntryProcessorChangeRule();
        String source = MAP.formatted("""
                prices.executeOnKey("a", entry -> {
                    List<String> list = entry.getValue();
                    list.add("1");
                    return null;
                });
                """);
        assertThat(RuleTests.check(rule, source)).hasSize(1);
        assertThat(RuleTests.check(rule, source.replace("return null;", "entry.setValue(list); return null;")))
                .isEmpty();
        assertThat(RuleTests.check(rule, source.replace("executeOnKey", "local"))).isEmpty();
    }

    @Test
    public void avoidsNullChecksForOtherMaps() {
        HazelcastNullEntryRule rule = new HazelcastNullEntryRule();
        String program = MAP.formatted("prices.set(\"key\", null); prices.containsKey(null); prices.get(\"id\");");
        assertThat(RuleTests.check(rule, program)).hasSize(2);
        assertThat(RuleTests.check(rule, program.replace("com.hazelcast.map.IMap", "java.util.HashMap")
                .replace("IMap<", "HashMap<"))).isEmpty();
    }

    @Test
    public void validatesBackupCountImmediatelyOnEachSetter() {
        String body = """
                import com.hazelcast.config.MapConfig;
                class Orders {
                    public MapConfig config() { return new MapConfig("data")%s; }
                }
                """;
        HazelcastBackupCountRule rule = new HazelcastBackupCountRule();
        assertThat(RuleTests.check(rule, body.formatted(".setBackupCount(0).setAsyncBackupCount(6)"))).isEmpty();
        assertThat(RuleTests.check(rule, body.formatted(".setAsyncBackupCount(6).setBackupCount(0)"))).hasSize(1);
        assertThat(RuleTests.check(rule, body.formatted(".setBackupCount(6).setAsyncBackupCount(1)"))).hasSize(1);
        assertThat(RuleTests.check(rule, body.formatted(".setBackupCount(-1)"))).hasSize(1);
        assertThat(RuleTests.check(rule, body.formatted(".setBackupCount(7)").replace("com.hazelcast.config", "own")))
                .isEmpty();
    }
}
