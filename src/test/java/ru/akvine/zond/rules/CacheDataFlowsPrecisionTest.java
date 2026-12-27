package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CachedMissAfterCreationRule;
import ru.akvine.zond.rules.logical.CachedPerCallCheckRule;
import ru.akvine.zond.rules.logical.InvalidSynchronousCacheRule;
import ru.akvine.zond.rules.logical.StaleCacheRefillRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class CacheDataFlowsPrecisionTest {
    private static final String CATALOG = """
            import org.springframework.cache.annotation.*;
            import java.util.Optional;
            @Service @CacheConfig(cacheNames="offers")
            class Reader {
                @Qualifier("primary") private PriceRepository store;
                @Cacheable(key="#root.args[0]" OPTIONS)
                public Optional<Price> load(long id) { return fetch(id); }
                private Optional<Price> fetch(long id) {
                    PriceRepository alias = store;
                    return alias.findById(id);
                }
            }
            @Service class Writer {
                @Qualifier("primary") private PriceRepository prices;
                WRITE
                public void create(long id, Price price) { save(price); }
                private void save(Price price) { prices.save(price); }
            }
            """;
    private static final String EVICT = "@CacheEvict(value=\"offers\", key=\"#p0\")";
    private static final String POLICY = """
            class Rates {
                private EntitlementPolicy policy;
                @Cacheable(value="rates", key="{#id, #country}" OPTIONS)
                public Rate find(long id, String country) {
                    ACTION
                    return new Rate(id, country);
                }
                private void check(long id) { policy.verifyPermission(id); }
            }
            """;

    @Test
    public void tracesRepositoryAcrossBeansPrivateHelpersAndAliases() {
        String code = catalog("", EVICT);
        assertThat(stale(code)).singleElement().satisfies(v -> assertThat(v.message()).contains("load", "create", "offers"));
        assertThat(negative(code)).isEmpty();
        assertThat(negative(catalog("", ""))).hasSize(1);
        assertThat(stale(catalog("", ""))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", unless=\"#result != null\"", ", unless=\"false\""})
    public void detectsCachingOfAnEmptyOptional(String options) {
        assertThat(negative(catalog(options, ""))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {", unless=\"#result == null\"", ", condition=\"false\"", ", unless=\"true\"",
            ", cacheResolver=\"custom\"", ", condition=\"#id > 5\"", ", unless=\"@policy.reject(#result)\""})
    public void doesNotAssumeMissesAreCached(String options) {
        assertThat(negative(catalog(options, ""))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@CacheEvict(value=\"offers\", allEntries=true)",
            "@CacheEvict(value=\"offers\", key=\"#a0\")", "@CachePut(value=\"offers\", key=\"#result.code\")",
            "@CacheEvict(value=\"offers\", keyGenerator=\"custom\")", "@CacheEvict(cacheResolver=\"derived\")"})
    public void doesNotAssumeThatAnInvalidationIsMissing(String annotations) {
        assertThat(negative(catalog("", annotations))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"@CacheEvict(value=\"offers\", key=\"#p1\")", "@CacheEvict(value=\"other\", allEntries=true)",
            "@CacheEvict(value=\"offers\", cacheManager=\"different\", allEntries=true)"})
    public void anotherRegionOrAnotherKeyDoesNotUpdateTheMiss(String annotations) {
        assertThat(negative(catalog("", annotations))).hasSize(1);
        assertThat(stale(catalog("", annotations))).isEmpty();
    }

    @Test
    public void distinguishesQualifiersRepositoriesAndOptionalOf() {
        for (String code : List.of(catalog("", EVICT).replace("primary\") private PriceRepository prices",
                        "archive\") private PriceRepository prices"),
                catalog("", EVICT).replace("PriceRepository prices", "InvoiceRepository prices"))) {
            assertThat(stale(code)).isEmpty();
            assertThat(negative(code.replace(EVICT, ""))).isEmpty();
        }
        String nonNull = catalog("", "").replace("return fetch(id);", "return Optional.of(fetch(id).orElseThrow());");
        assertThat(negative(nonNull)).isEmpty();
    }

    @Test
    public void onlyDataFlowIntoTheReturnedObjectCounts() {
        String code = catalog("", EVICT).replace("return fetch(id);", "audit(fetch(id)); return Optional.empty();");
        assertThat(stale(code)).isEmpty();
        assertThat(negative(code.replace(EVICT, ""))).isEmpty();
    }

    @Test
    public void distinguishesEntityTypesAndManualInvalidation() {
        String code = """
                class Stock {
                    private EntityManager em;
                    @Cacheable("stock") public Optional<Item> load(Long id) {
                        return Optional.ofNullable(em.find(Item.class, id));
                    }
                    public void create(Item item) { em.persist(item); }
                }
                """;
        assertThat(negative(code)).hasSize(1);
        assertThat(negative(code.replace("create(Item", "create(Invoice"))).isEmpty();
        assertThat(negative(code.replace("em.persist(item);", "em.persist(item); manager.getCache(\"stock\").clear();")))
                .isEmpty();
    }

    @Test
    public void managerCanRejectNullValues() {
        String manager = """
                @Configuration class Managers {
                    @Bean CacheManager prices() {
                        ConcurrentMapCacheManager local = new ConcurrentMapCacheManager();
                        local.setAllowNullValues(false);
                        return local;
                    }
                }
                """;
        assertThat(negative(catalog("", "") + manager)).isEmpty();
    }

    @Test
    public void rejectsIllegalCombinationsInCompositeAnnotationsAndIgnoresUnrelatedApis() {
        String source = """
                class Example {
                    static final boolean ENABLED = true;
                    @Caching(cacheable=@Cacheable(value="main", sync=ENABLED), evict=@CacheEvict("old"))
                    public Item one(int id) { return find(id); }
                    @Cacheable(value="main", sync=false, unless="true")
                    public Item two(int id) { return find(id); }
                    @other.Cacheable(value="custom", sync=true, unless="false")
                    public Item three(int id) { return find(id); }
                    @Cacheable(value="main", sync=true, condition="false", unless="false")
                    public Item four(int id) { return find(id); }
                }
                """;
        assertThat(new InvalidSynchronousCacheRule().checkContext(sample(source)))
                .extracting(Violation::line).containsExactly(3, 9);
    }

    @Test
    public void distinguishesInlineGuardsFromDeferredCodeAndNormalizesDisabledCaching() {
        for (String action : List.of("check(id);", "policy.requirePermission(id);")) {
            assertThat(guards("", action)).hasSize(1);
            assertThat(guards(", unless=\"true\"", action)).isEmpty();
            assertThat(guards(", condition=\"false\"", action)).isEmpty();
        }
        for (String action : List.of("Runnable r = () -> check(id);", "if (false) { check(id); }",
                "files.checkAccess(path);", "audit.checkPermission(id);", "policy.recordAccess(id);")) {
            assertThat(guards("", action)).as(action).isEmpty();
        }
    }

    private List<Violation> guards(String options, String action) {
        return new CachedPerCallCheckRule().checkContext(sample(POLICY.replace("ACTION", action)
                .replace("OPTIONS", options)));
    }

    private String catalog(String options, String write) {
        return CATALOG.replace("OPTIONS", options).replace("WRITE", write);
    }

    private List<Violation> negative(String source) {
        return new CachedMissAfterCreationRule().checkContext(sample(source));
    }

    private List<Violation> stale(String source) {
        return new StaleCacheRefillRule().checkContext(sample(source));
    }
}
