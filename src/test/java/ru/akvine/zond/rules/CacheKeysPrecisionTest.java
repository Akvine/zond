package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CacheEvictKeyMismatchRule;
import ru.akvine.zond.rules.logical.CacheKeyCollisionRule;
import ru.akvine.zond.rules.logical.CacheKeyMissingParameterRule;
import ru.akvine.zond.rules.logical.CacheKeyMissingTenantRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;
import static ru.akvine.zond.rules.EnterpriseSamples.verify;

public class CacheKeysPrecisionTest {
    @ParameterizedTest
    @ValueSource(strings = {"#id", "#root.args[0]", "'id:' + #p0", "#id + ':#lang'", "#id + ':' + '#a1'"})
    public void quotedTextAndArgumentReferencesHaveDifferentMeaning(String key) {
        String code = """
                @CacheConfig(cacheNames = "news", cacheManager = "nearby")
                class Articles {
                    @Cacheable(key="%s") public String headline(long id, String lang) {
                        String locale = lang.toLowerCase();
                        String result = articles.read(id, locale);
                        return result;
                    }
                }
                """;
        verify(new CacheKeyMissingParameterRule(), code.formatted(key),
                code.formatted("#root.args[0] + ':' + #root.args[1]"));
    }

    @Test
    public void reachableBranchCanDetermineAResult() {
        String code = """
                class Events {
                    @Cacheable(value="news", key="#id") public String subject(long id, boolean detailed) {
                        if (detailed) { return full(id); }
                        return summary(id);
                    }
                }
                """;
        verify(new CacheKeyMissingParameterRule(), code, code.replace("#id", "{#id, #detailed}"));
    }

    @Test
    public void ignoresNonContributingArgumentsAndUsesOfRootArguments() {
        String code = """
                class Articles {
                    @Cacheable(value="news", key="#id") public String subject(long id, String trace) {
                        log.info(trace);
                        return load(id, trace);
                    }
                    private String load(long id, String trace) { return dao.title(id); }
                    @Cacheable(value="items", key="#root.args") public Item item(String locale, long id) {
                        return dao.find(id, locale);
                    }
                    @Cacheable(value="profile", key="#id") public Profile cached(long id, String tag) {
                        return dao.profile(id);
                    }
                }
                """;
        assertThat(new CacheKeyMissingParameterRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void recognizesTenantUsingAnAliasAndDoesNotConfuseAuditContextWithData() {
        String code = """
                class Stock {
                    @Cacheable(value="stock", key="#id") public Item read(long id, String organizationId) {
                        String owner = organizationId;
                        return dao.find(owner, id);
                    }
                    @Cacheable("regions") public Region region(int code) {
                        log.info(TenantContext.currentTenant());
                        return regions.find(code);
                    }
                }
                """;
        verify(new CacheKeyMissingTenantRule(), code, code.replace("#id", "{#id, #organizationId}"));
    }

    @Test
    public void constantNamesCanAgreeDespiteDifferentSpelling() {
        String code = """
                class Products {
                    private static final String REGION = "prices";
                    @Cacheable(value=REGION, key="'current:' + #item") public Price load(long item) { return find(item); }
                    @CachePut(value="prices", key="'current:' + #a0") public String save(Long id) { return saveRaw(id); }
                }
                """;
        verify(new CacheKeyCollisionRule(), code,
                code.replace("'current:' + #a0", "'archive:' + #a0"));
    }

    @Test
    public void managersPayloadsAndConstantsAreResolvedIndependently() {
        String code = """
                class Users {
                    private static final String REGION = "profiles";
                    @Cacheable(REGION) public Profile value(long id) { return lookup(id); }
                    @Cacheable("profiles") public Optional<Profile> maybe(long id) { return Optional.of(value(id)); }
                    @Cacheable(value="profiles", cacheManager="audit") public String history(long id) { return log(id); }
                }
                class Photos {
                    private static final String REGION = "photos";
                    @Cacheable(REGION) public Photo value(long id) { return lookup(id); }
                }
                """;
        assertThat(new CacheKeyCollisionRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void collisionDoesNotAssumeSiblingConditionsAreActiveOrUseTheSameKeyGenerator() {
        String code = """
                class Data {
                    @Cacheable(value="r", keyGenerator="a") public User a(String id) { return load(id); }
                    @Cacheable(value="r", keyGenerator="b") public Invoice b(String id) { return find(id); }
                    @Cacheable(value="r", condition="#id != null") public City c(String id) { return fetch(id); }
                    @Cacheable(value="r", condition="#id == null") public String d(String id) { return code(id); }
                    @vendor.Cacheable("r") public Price price(String id) { return getPrice(id); }
                    @Cacheable("r") public String name(String id) { return getName(id); }
                }
                """;
        assertThat(new CacheKeyCollisionRule().checkContext(sample(code))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"'old:' + #id", "#root.args[1]", "'current:' + #a1", "#id + '-suffix'"})
    public void evictUsesDifferentPrefixOrArgument(String evict) {
        String code = """
                class Accounts {
                    @Cacheable(value="accounts", key="'current:' + #id") public String get(String id, String bank) { return name(id); }
                    @CacheEvict(value="accounts", key="%s") public void clear(String id, String bank) {}
                }
                """;
        verify(new CacheEvictKeyMismatchRule(), code.formatted(evict), code.formatted("'current:'+#root.args[0]"));
    }

    @Test
    public void canonicalizesBoxingAndReorderedParameters() {
        String code = """
                class Accounts {
                    @Cacheable(value="accounts", key="#id") public String get(long id, String bank) { return name(id); }
                    @CacheEvict(value="accounts", key="#id") public void clear(String branch, Long id) {}
                }
                """;
        assertThat(new CacheEvictKeyMismatchRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void anUnrelatedManagerCannotSupplyAnOmittedInput() {
        String flow = """
                @Configuration class Stores {
                    @Bean public CacheManager a() { return new ConcurrentMapCacheManager(); }
                    @Bean public CacheManager b() { return new ConcurrentMapCacheManager(); }
                }
                class Messages {
                    @Cacheable(value="labels", key="#code") public String message(String code, String language) {
                        return code + language;
                    }
                }
                """;
        verify(new CacheKeyMissingParameterRule(), flow, flow.replace("#code", "{#code,#language}"));
    }
}
