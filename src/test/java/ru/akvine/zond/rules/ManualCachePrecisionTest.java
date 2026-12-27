package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.NonAtomicCacheVersionRule;
import ru.akvine.zond.rules.concurrency.RedisLockReleaseRule;
import ru.akvine.zond.rules.logical.AutomaticCacheVersionBypassRule;
import ru.akvine.zond.rules.logical.ConflictingCacheOptionsRule;
import ru.akvine.zond.rules.logical.LocalCacheNeverInvalidatedRule;
import ru.akvine.zond.rules.logical.LostCacheInvalidationRule;
import ru.akvine.zond.rules.logical.RedisNonAtomicExpirationRule;
import ru.akvine.zond.rules.performance.CacheMissNotRecheckedRule;
import ru.akvine.zond.rules.performance.CacheStampedeRiskRule;
import ru.akvine.zond.rules.performance.RedisKeysInProductionRule;
import ru.akvine.zond.rules.performance.UnboundedCacheFailureFallbackRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ManualCachePrecisionTest {
    private static final String STORE = """
            class Offers {
                private RedisTemplate<String, Offer> redis;
                private RedisTemplate<String, Offer> archive;
                private Cache<String, Offer> local;
                private OfferRepository offers;
                public void work(String key, String other, Offer next) {
                    ValueOperations<String, Offer> values = redis.opsForValue();
                    BODY
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"values.set(key, next); redis.expire(key, timeout);",
            "ValueOperations alias = values; alias.set(key,next); redis.expireAt(key, date);",
            "values.setIfAbsent(key, next); String k = key; redis.expire(k, ttl);",
            "redis.multi(); redis.exec(); values.set(key,next); redis.expire(key, ttl);",
            "archive.multi(); values.set(key,next); redis.expire(key, ttl); archive.exec();",
            "values.set(key,next); redis.multi(); redis.expire(key, ttl); redis.exec();",
            "redis.multi(); values.set(key,next); redis.discard(); redis.expire(key, ttl);"})
    public void detectsExpirationEvenWithUnrelatedTransactions(String body) {
        assertThat(check(new RedisNonAtomicExpirationRule(), body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"values.set(key, next, ttl); redis.expire(key, ttl);",
            "values.set(key, next); redis.expire(other, ttl);",
            "values.set(key, next); archive.expire(key, ttl);",
            "redis.multi(); values.set(key, next); redis.expire(key, ttl); redis.exec();",
            "if (flag) { values.set(key,next); } else { redis.expire(key, ttl); }",
            "values.set(key, next); key = other; redis.expire(key, ttl);",
            "values.set(key,next); redis.delete(key); redis.expire(key, ttl);",
            "values.set(key,next); Runnable later = () -> redis.expire(key, ttl);"})
    public void respectsKeyAndTransactionBoundaries(String body) {
        assertThat(check(new RedisNonAtomicExpirationRule(), body)).isEmpty();
    }

    @Test
    public void redisGlobSupportsClassExpressionsConstantsAndEscaping() {
        RedisKeysInProductionRule rule = new RedisKeysInProductionRule();
        assertThat(check(rule, "final String mask = \"rate:[ab]\"; redis.keys(mask);")).hasSize(1);
        assertThat(check(rule, "redis.keys(key + \"?\");")).hasSize(1);
        assertThat(check(rule, "redis.keys(\"literal\\\\*\");")).isEmpty();
        assertThat(check(rule, "custom.keys(\"*\");")).isEmpty();
    }

    @Test
    public void deletingAfterASeparateOwnershipReadIsNotAnAtomicRelease() {
        String body = """
                String lockKey = key;
                if (Boolean.TRUE.equals(values.setIfAbsent(lockKey, next, ttl))) {
                    try { reserve(); }
                    finally { if (next.equals(values.get(lockKey))) { redis.delete(lockKey); } }
                }
                """;
        RedisLockReleaseRule rule = new RedisLockReleaseRule();
        assertThat(check(rule, body)).hasSize(1);
        assertThat(check(rule, body.replace("redis.delete(lockKey)", "redis.execute(script, keys, next)"))).isEmpty();
        assertThat(check(rule, body.replace("redis.delete(lockKey)", "redis.delete(other)"))).isEmpty();
        assertThat(check(rule, body.replace("redis.delete(lockKey)", "archive.delete(lockKey)"))).isEmpty();
        assertThat(check(rule, "values.setIfAbsent(key,next,ttl); redis.delete(key);")).isEmpty();
        assertThat(check(rule, "String clockKey = key; values.setIfAbsent(clockKey,next,ttl); redis.delete(clockKey);"))
                .isEmpty();
    }

    @Test
    public void watchMustCoverTheComparisonAndTheSameKey() {
        NonAtomicCacheVersionRule rule = new NonAtomicCacheVersionRule();
        String body = """
                redis.watch(key);
                Offer last = values.get(key);
                if (last == null || last.getVersion() < next.getVersion()) {
                    redis.multi();
                    values.set(key, next);
                    redis.exec();
                }
                """;
        assertThat(check(rule, body)).isEmpty();
        assertThat(check(rule, body.replace("watch(key)", "watch(other)"))).hasSize(1);
        assertThat(check(rule, body.replace("redis.watch(key);", ""))).hasSize(1);
        assertThat(check(rule, body.replace("redis.multi();", "redis.unwatch(); redis.multi();"))).hasSize(1);
        assertThat(check(rule, body.replace("set(key,", "set(other,"))).isEmpty();
        assertThat(check(rule, body.replace("getVersion", "price"))).isEmpty();
    }

    @Test
    public void implicitWriteOnlyMattersIfItCanReplaceTheManuallyCheckedEntry() {
        String source = """
                class View {
                    private CacheManager manager;
                    @Cacheable("offers")
                    public Offer get(String sku) {
                        Cache cache = manager.getCache("offers");
                        Offer old = cache.get(sku, Offer.class);
                        Offer current = latest(sku);
                        if (old == null || current.revision() > old.revision()) { cache.put(sku, current); }
                        return current;
                    }
                }
                """;
        AutomaticCacheVersionBypassRule rule = new AutomaticCacheVersionBypassRule();
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(rule.checkContext(sample(source.replace("getCache(\"offers\")", "getCache(\"drafts\")")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("return current;", "return old;")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("cache.put(sku", "cache.put(other")))).isEmpty();
    }

    @Test
    public void secondaryCacheCheckMustOccurBeforeTheLoadAndForTheSameEntry() {
        String code = """
                Offer item = local.getIfPresent(key);
                if (item != null) { return; }
                synchronized (this) {
                    CHECK
                    Offer result = offers.findBySku(key);
                    local.put(key, result);
                }
                """;
        CacheMissNotRecheckedRule rule = new CacheMissNotRecheckedRule();
        assertThat(check(rule, code.replace("CHECK", ""))).hasSize(1);
        assertThat(check(rule, code.replace("CHECK", "if (local.getIfPresent(other) != null) { return; }"))).hasSize(1);
        assertThat(check(rule, code.replace("CHECK", "if (local.getIfPresent(key) != null) { return; }"))).isEmpty();
        assertThat(check(rule, code.replace("CHECK", "").replace("local.put", "local.getIfPresent(key); local.put")))
                .hasSize(1);
        assertThat(check(rule, code.replace("CHECK", "local.getIfPresent(key);"))).hasSize(1);
        assertThat(check(rule, code.replace("CHECK", "").replace("offers.findBySku(key)", "next"))).isEmpty();
        assertThat(check(rule, code.replace("CHECK", "").replace("put(key", "put(other"))).isEmpty();
    }

    @Test
    public void logsAreNotRetryDeliveryAndRethrowingIsNotSwallowing() {
        String code = """
                offers.save(next);
                try { redis.delete(key); } catch (RuntimeException failure) { ACTION }
                """;
        LostCacheInvalidationRule rule = new LostCacheInvalidationRule();
        assertThat(check(rule, code.replace("ACTION", "log.warn(\"unavailable\", failure);"))).hasSize(1);
        assertThat(check(rule, code.replace("ACTION", ""))).hasSize(1);
        assertThat(check(rule, code.replace("ACTION", "throw failure;"))).isEmpty();
        assertThat(check(rule, code.replace("ACTION", "outbox.save(key);"))).isEmpty();
        assertThat(check(rule, code.replace("ACTION", "").replace("offers.save(next);", ""))).isEmpty();
    }

    @Test
    public void onlyDirectUnboundedDatabaseFallbackIsReported() {
        String code = """
                class Catalog {
                    private OfferRepository offers;
                    private StringRedisTemplate redis;
                    private Semaphore permits;
                    public String fetch(String sku) {
                        try { return redis.opsForValue().get(sku); }
                        catch (RedisConnectionFailureException ex) { return offers.findBySku(sku); }
                    }
                }
                """;
        UnboundedCacheFailureFallbackRule rule = new UnboundedCacheFailureFallbackRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("public String", "@RateLimiter public String")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("return offers", "permits.acquire(); return offers")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("offers.findBySku(sku)", "null")))).isEmpty();
    }

    @Test
    public void localAndRemoteCacheShareTheSameKeyAndPayload() {
        String source = """
                class QuoteReader {
                    private StringRedisTemplate redis;
                    private Cache<String, String> local;
                    public String get(String id) {
                        String hit = local.getIfPresent(id);
                        if (hit != null) { return hit; }
                        String copy = redis.opsForValue().get(id);
                        local.put(id, copy);
                        return copy;
                    }
                    public void update(String id) { redis.delete(id); }
                }
                """;
        LocalCacheNeverInvalidatedRule rule = new LocalCacheNeverInvalidatedRule();
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(rule.checkContext(sample(source.replace("redis.delete(id);", "redis.delete(id); local.invalidate(id);"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(source.replace("local.put(id, copy)", "local.put(id, hit)")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("redis.delete(id)", "redis.delete(\"other\")")))).isEmpty();
    }

    @Test
    public void repositoryLoadsInCacheableMethodsCanAlsoCauseStampedes() {
        String code = """
                class Service {
                    private ItemRepository items;
                    @Cacheable("items") public Item get(int id) { return items.findById(id); }
                }
                """;
        CacheStampedeRiskRule rule = new CacheStampedeRiskRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("\"items\"", "value=\"items\", sync=true")))).isEmpty();
        String field = "@Repository class ItemRepository { private Item item; "
                + "public Item findById(int id) { return item; } }";
        assertThat(rule.checkContext(sample(code + field))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("return items.findById(id);",
                "audit(items.findById(id)); return null;")))).isEmpty();
    }

    @Test
    public void explicitOptionsConflictEvenWithACompositeAnnotation() {
        String code = """
                class Catalog {
                    @Caching(put = @CachePut(value="sku", key="#id", keyGenerator="a"))
                    public Item save(Long id) { return new Item(); }
                    @Cacheable(value="sku", cacheManager="m", cacheResolver="r")
                    public Item read(Long id) { return new Item(); }
                }
                """;
        ConflictingCacheOptionsRule rule = new ConflictingCacheOptionsRule();
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactly(2, 4);
        assertThat(rule.checkContext(sample(code.replace("keyGenerator=\"a\"", "keyGenerator=\"\"")
                .replace(", cacheResolver=\"r\"", "")))).isEmpty();
    }

    private List<Violation> check(EnterpriseRule rule, String body) {
        return rule.checkContext(sample(STORE.replace("BODY", body)));
    }
}
