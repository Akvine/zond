package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CacheEvictInTransactionRule;
import ru.akvine.zond.rules.logical.CacheWithoutEvictionRule;
import ru.akvine.zond.rules.logical.CachePutOnRollbackRule;
import ru.akvine.zond.rules.logical.CachedValueModifiedRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class CacheManagerPrecisionTest {
    private static final String MANAGERS = """
            @Configuration class Caches {
                @Bean(name={"safe", "delayed"}) @Primary
                public CacheManager backed() {
                    return new TransactionAwareCacheManagerProxy(new ConcurrentMapCacheManager());
                }
                @Bean public CacheManager local() { return new ConcurrentMapCacheManager(); }
            }
            """;

    @Test
    public void selectsExplicitManagerClassDefaultsAndAliases() {
        String code = """
                @CacheConfig(cacheManager="local") class Prices {
                    @Transactional @CacheEvict("prices") public void update() {}
                    @Transactional @CachePut(value="prices", cacheManager="safe") public Item publish() { return item; }
                    @Transactional @CacheEvict(value="prices", cacheManager="delayed") public void clear() {}
                }
                class Stock {
                    @CacheEvict("stock") @Transactional public void save() {}
                    @CachePut(value="stock", cacheManager="local") @Transactional public Item put() { return item; }
                }
                """;
        assertThat(beforeCommit(code + MANAGERS)).extracting(Violation::line).containsExactly(2, 8);
    }

    @Test
    public void explicitDisableDoesNotEnableSynchronization() {
        String code = """
                class Config {
                    @Bean public RedisCacheManager cacheManager() {
                        RedisCacheManager manager = RedisCacheManager.builder(connection).build();
                        manager.setTransactionAware(false);
                        return manager;
                    }
                }
                class Prices { @Transactional @CacheEvict("prices") public void update() {} }
                """;
        assertThat(beforeCommit(code)).hasSize(1);
        assertThat(beforeCommit(code.replace("(false)", "(true)"))).isEmpty();
    }

    @Test
    public void beforeInvocationIsImmediateEvenWithADecorator() {
        String code = """
                class Prices {
                    @CacheEvict(value="prices", beforeInvocation=true) @Transactional public void change() {}
                    @CacheEvict(value="prices", beforeInvocation=true, allEntries=true) @Transactional public void reset() {}
                    @CacheEvict(value="prices", allEntries=true) @Transactional public void after() {}
                }
                """;
        assertThat(beforeCommit(code + MANAGERS)).extracting(Violation::line).containsExactly(2, 3);
    }

    @Test
    public void earlyClearingDoesNotDependOnUnrelatedWords() {
        String code = """
                class Audit { public void transactionAware() {} }
                class Prices { @CacheEvict("prices") @Transactional public void change() {} }
                """;
        assertThat(beforeCommit(code)).hasSize(1);
    }

    @Test
    public void followsSynchronousHelperIntoAnotherBeanOnly() {
        String code = """
                class Stock {
                    private final Prices prices;
                    @Transactional public void write() { adjust(); }
                    private void adjust() { prices.drop(1L); }
                }
                class Prices {
                    @CacheEvict("prices") public void drop(Long id) {}
                }
                """;
        assertThat(beforeCommit(code)).extracting(Violation::line).containsExactly(4);
        assertThat(beforeCommit(code.replace("@CacheEvict", "@Async @CacheEvict"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Transactional(propagation=Propagation.NOT_SUPPORTED) @CacheEvict(\"prices\")",
            "@Transactional(propagation=Propagation.NEVER) @CacheEvict(\"prices\")",
            "@Transactional(propagation=Propagation.SUPPORTS) @CacheEvict(\"prices\")",
            "@Transactional @CacheEvict(value=\"prices\", condition=\"false\")",
            "@Transactional @vendor.CacheEvict(\"prices\")",
            "@Transactional(readOnly=true) @CachePut(\"prices\")"
    })
    public void noActiveWritingTransactionOrInactiveOperation(String annotations) {
        assertThat(beforeCommit("class Stock { " + annotations + " public Item put() { return item; } }")).isEmpty();
    }

    @Test
    public void lifetimeAndManualInvalidationBelongToTheirOwnCache() {
        String code = """
                @Service class Prices {
                    private CacheManager cacheManager;
                    @Cacheable("prices") public Item read(Long id) { return fetch(id); }
                    public Object stats() { return cacheManager.getCache("prices").get(1); }
                    public void snapshot() { cacheManager.getCacheNames(); }
                }
                class Other { public void unrelated() { builder.expireAfterWrite(1, MINUTES); } }
                """;
        assertThat(unbounded(code)).hasSize(1);
        assertThat(unbounded(code.replace("cacheManager.getCacheNames();",
                "cacheManager.getCache(\"prices\").evict(1L);"))).isEmpty();
    }

    @Test
    public void zeroRedisTtlDoesNotExpireEntries() {
        String code = """
                @Service class Prices { @Cacheable("prices") public Item read(long id) { return fetch(id); } }
                @@application.properties
                spring.cache.type=redis
                spring.cache.redis.time-to-live=0s
                """;
        assertThat(unbounded(code)).hasSize(1);
        assertThat(unbounded(code.replace("=0s", "=30s"))).isEmpty();
    }

    @Test
    public void expiryOfAnotherManagerDoesNotHidePermanentEntries() {
        String code = """
                @Configuration class Config {
                    @Bean public CacheManager remote() {
                        return RedisCacheManager.builder(factory)
                                .cacheDefaults(RedisCacheConfiguration.defaultCacheConfig().entryTtl(Duration.ofMinutes(2)))
                                .build();
                    }
                    @Bean public CacheManager local() { return new ConcurrentMapCacheManager(); }
                }
                @Service class Prices {
                    @Cacheable(value="prices", cacheManager="local") public Item a(long id) { return fetch(id); }
                    @Cacheable(value="prices", cacheManager="remote") public Item b(long id) { return fetch(id); }
                }
                """;
        assertThat(unbounded(code)).extracting(Violation::line).containsExactly(10);
    }

    @Test
    public void redisDoesNotHideMutationOfALocalCacheEntry() {
        String code = """
                @Configuration class Caches {
                    @Bean CacheManager remote() { return RedisCacheManager.builder(connection).build(); }
                    @Bean CacheManager local() { return new ConcurrentMapCacheManager(); }
                }
                class Catalog {
                    @Cacheable(value="items", cacheManager="remote") public Item remote(long id) { return read(id); }
                    @Cacheable(value="items", cacheManager="local") public Item local(long id) { return read(id); }
                }
                class Report {
                    private Catalog catalog;
                    public void build() {
                        Item item = catalog.local(1);
                        Item alias = item;
                        alias.setState("a");
                        Item other = catalog.remote(1);
                        other.setState("b");
                        Item replaced = catalog.local(1);
                        replaced.setState("c");
                        replaced = new Item();
                        replaced.setState("d");
                    }
                }
                """;
        CachedValueModifiedRule rule = new CachedValueModifiedRule();
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactly(14, 18);
        String copy = code.replace("return new ConcurrentMapCacheManager();", """
                ConcurrentMapCacheManager cache = new ConcurrentMapCacheManager();
                cache.setStoreByValue(true);
                return cache;
                """);
        assertThat(rule.checkContext(sample(copy))).isEmpty();
    }

    @Test
    public void rollbackRequiresActualTransactionSynchronizationInsideTheCacheAdvice() {
        String code = """
                @EnableTransactionManagement(order=10) @EnableCaching(order=20)
                @Configuration class Infrastructure {
                    @Bean CacheManager cache() { return new TransactionAwareCacheManagerProxy(target); }
                }
                class Orders {
                    @Transactional @Caching(put=@CachePut(value="orders", unless="#result == null"))
                    public Order save() {
                        TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                        return new Order();
                    }
                }
                """;
        CachePutOnRollbackRule rule = new CachePutOnRollbackRule();
        assertThat(rule.checkContext(sample(code))).isEmpty();
        String afterCompletion = code.replace("order=10", "order=30");
        assertThat(rule.checkContext(sample(afterCompletion))).hasSize(1);
        assertThat(rule.checkContext(sample(afterCompletion.replace("return new Order()", "return null")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("new TransactionAwareCacheManagerProxy(target)",
                "new ConcurrentMapCacheManager()")))).hasSize(1);
    }

    private List<Violation> beforeCommit(String project) {
        return new CacheEvictInTransactionRule().checkProject(sample(project).sources());
    }

    private List<Violation> unbounded(String project) {
        return new CacheWithoutEvictionRule().checkContext(sample(project));
    }
}
