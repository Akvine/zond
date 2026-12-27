package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;

public final class CacheAndTransactions {
    private CacheAndTransactions() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(733, """
                        import org.springframework.cache.annotation.*;
                        class Rates {
                            @Cacheable(value="rates", sync=true, unless="#result == null")
                            public Rate find(String code) { return query(code); }
                        }
                        """,
                        "sync=true", "sync=false"),
                change(734, """
                        import org.springframework.cache.annotation.*;
                        import java.util.Optional;
                        class Books {
                            private BookRepository books;
                            @Cacheable("isbn") public Optional<Book> lookup(String isbn) { return books.findById(isbn); }
                            public void add(Book book) { books.save(book); }
                        }
                        """,
                        "@Cacheable(\"isbn\")", "@Cacheable(value=\"isbn\", unless=\"#result == null\")"),
                pair(735, """
                        import org.springframework.cache.annotation.*;
                        class Catalog {
                            private ProductRepository products;
                            @Cacheable("goods")
                            public Product fetch(String sku) { return products.getById(sku); }
                            @CacheEvict(value="goods", allEntries=true)
                            public void revise(String sku, Product product) { products.save(product); }
                        }
                        """,
                        """
                        import org.springframework.cache.annotation.*;
                        class Catalog {
                            private ProductRepository products;
                            @Cacheable(value="goods", key="{#sku, #revision}")
                            public Product fetch(String sku, long revision) { return products.getById(sku); }
                            @CacheEvict(value="goods", allEntries=true)
                            public void revise(String sku, Product product) { products.save(product); }
                        }
                        """),
                pair(736, """
                        import org.springframework.cache.annotation.*;
                        class Catalog {
                            private AccessPolicy policy;
                            @Cacheable("reports") public Report find(String name) {
                                policy.requirePermission(name);
                                return load(name);
                            }
                        }
                        """,
                        """
                        import org.springframework.cache.annotation.*;
                        class Catalog {
                            private AccessPolicy policy;
                            private ReportLoader reports;
                            public Report find(String name) {
                                policy.requirePermission(name);
                                return reports.load(name);
                            }
                        }
                        class ReportLoader {
                            @Cacheable("reports") public Report load(String name) { return query(name); }
                        }
                        """),
                change(737, """
                        class Billing {
                            private StringRedisTemplate redis;
                            public void run(String lockKey, String owner) {
                                if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lockKey, owner, Duration.ofSeconds(30)))) {
                                    try { charge(); } finally { redis.delete(lockKey); }
                                }
                            }
                        }
                        """,
                        "redis.delete(lockKey);", "redis.execute(releaseIfOwned, List.of(lockKey), owner);"),
                change(738, """
                        class Offers {
                            private RedisTemplate<String, Offer> redis;
                            public void publish(String key, Offer next) {
                                Offer cached = redis.opsForValue().get(key);
                                if (cached == null || cached.version() < next.version()) {
                                    redis.opsForValue().set(key, next);
                                }
                            }
                        }
                        """,
                        "redis.opsForValue().set(key, next);", "redis.execute(replaceIfNewer, List.of(key), next);"),
                pair(739, """
                        import org.springframework.cache.annotation.*;
                        class Prices {
                            private CacheManager manager;
                            @Cacheable("prices")
                            public Price fetch(String code) {
                                Cache cache = manager.getCache("prices");
                                Price cached = cache.get(code, Price.class);
                                Price next = load(code);
                                if (cached == null || next.version() > cached.version()) { cache.put(code, next); }
                                return next;
                            }
                        }
                        """,
                        """
                        import org.springframework.cache.annotation.*;
                        class Prices {
                            private CacheManager manager;
                            public Price fetch(String code) {
                                Cache cache = manager.getCache("prices");
                                Price cached = cache.get(code, Price.class);
                                Price next = load(code);
                                if (cached == null || next.version() > cached.version()) { cache.put(code, next); }
                                return next;
                            }
                        }
                        """),
                pair(740, """
                        class Orders {
                            private Cache<Long, Order> cache;
                            private OrderRepository orders;
                            public Order find(long id) {
                                Order cached = cache.getIfPresent(id);
                                if (cached != null) { return cached; }
                                synchronized (this) {
                                    Order order = orders.getById(id);
                                    cache.put(id, order);
                                    return order;
                                }
                            }
                        }
                        """,
                        """
                        class Orders {
                            private Cache<Long, Order> cache;
                            private OrderRepository orders;
                            public Order find(long id) {
                                Order cached = cache.getIfPresent(id);
                                if (cached != null) { return cached; }
                                synchronized (this) {
                                    Order ready = cache.getIfPresent(id);
                                    if (ready != null) { return ready; }
                                    Order order = orders.getById(id);
                                    cache.put(id, order);
                                    return order;
                                }
                            }
                        }
                        """),
                change(741, """
                        class Accounts {
                            private AccountRepository accounts;
                            private Cache cache;
                            public void rename(Account account) {
                                accounts.save(account);
                                try { cache.evict(account.id()); }
                                catch (RuntimeException unavailable) { log.warn("cache", unavailable); }
                            }
                        }
                        """,
                        "log.warn(\"cache\", unavailable);", "retryQueue.publish(account.id());"),
                change(742, """
                        class Routes {
                            private StringRedisTemplate redis;
                            private RouteRepository routes;
                            public String load(String code) {
                                try { return redis.opsForValue().get(code); }
                                catch (RedisConnectionFailureException outage) { return routes.findByCode(code); }
                            }
                        }
                        """,
                        "public String load", "@Bulkhead(name=\"routes\") public String load"),
                change(743, """
                        class Stores {
                            private Cache<String, String> local;
                            private StringRedisTemplate redis;
                            public String find(String name) {
                                String known = local.getIfPresent(name);
                                if (known != null) { return known; }
                                String value = redis.opsForValue().get(name);
                                if (value != null) { local.put(name, value); }
                                return value;
                            }
                            public void drop(String name) { redis.delete(name); }
                        }
                        """,
                        "redis.delete(name);", "redis.delete(name); local.invalidate(name);"),
                change(744, """
                        import org.springframework.cache.annotation.*;
                        class Rates {
                            @Cacheable(value="rates", key="#code", keyGenerator="regional")
                            public Rate load(String code) { return find(code); }
                        }
                        """,
                        ", keyGenerator=\"regional\"", ""));
    }
}
