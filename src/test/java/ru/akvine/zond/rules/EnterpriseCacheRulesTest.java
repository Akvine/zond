package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.CacheEvictKeyMismatchRule;
import ru.akvine.zond.rules.logical.CacheKeyCollisionRule;
import ru.akvine.zond.rules.logical.CacheKeyMissingParameterRule;
import ru.akvine.zond.rules.logical.CacheKeyMissingTenantRule;
import ru.akvine.zond.rules.logical.RedisNonAtomicExpirationRule;
import ru.akvine.zond.rules.performance.CacheStampedeRiskRule;
import ru.akvine.zond.rules.performance.RedisKeysInProductionRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterpriseCacheRulesTest {
    @Test
    public void cacheKeyCollision() {
        verify(new CacheKeyCollisionRule(), """
                class S { @Cacheable("users") public User user(Long id){return repo.get(id);} @Cacheable("users") public Item item(Long id){return items.get(id);} }
                """, """
                class S { @Cacheable("users") public User user(Long id){return repo.get(id);} @Cacheable("users") public User item(Long id){return items.get(id);} }
                """);
    }

    @Test
    public void cacheKeyMissingTenant() {
        verify(new CacheKeyMissingTenantRule(), """
                class S { @Cacheable(value="prices",key="#id") public Price price(Long id,String tenantId){ return repo.find(id,tenantId); } }
                """, """
                class S { @Cacheable(value="prices",key="#id + #p1") public Price price(Long id,String tenantId){ return repo.find(id,tenantId); } }
                """);
    }

    @Test
    public void cacheKeyMissingParameter() {
        verify(new CacheKeyMissingParameterRule(), """
                class S { @Cacheable(value="prices",key="#id") public Price price(Long id,String currency){ return repo.find(id,currency); } }
                """, """
                class S { @Cacheable(value="prices",key="#id + #p1") public Price price(Long id,String currency){ return repo.find(id,currency); } }
                """);
    }

    @Test
    public void cacheEvictKeyMismatch() {
        verify(new CacheEvictKeyMismatchRule(), """
                class S { @Cacheable("users") public User user(Long id){return repo.get(id);} @CacheEvict(value="users",key="'other'") public void update(Long id){} }
                """, """
                class S { @Cacheable("users") public User user(Long id){return repo.get(id);} @CacheEvict(value="users",key="#id") public void update(Long id){} }
                """);
    }

    @Test
    public void cacheStampedeRisk() {
        verify(new CacheStampedeRiskRule(), """
                class S { RestTemplate rest; @Cacheable(value="prices") public Price get(Long id){return rest.getForObject(url,Price.class);} }
                """, """
                class S { RestTemplate rest; @Cacheable(value="prices",sync=true) public Price get(Long id){return rest.getForObject(url,Price.class);} }
                """);
    }

    @Test
    public void redisKeysInProduction() {
        verify(new RedisKeysInProductionRule(), """
                class S { StringRedisTemplate redis; void run(){redis.keys("order:*");} }
                """, """
                class S { StringRedisTemplate redis; void run(){redis.scan("order:*");} }
                """);
    }

    @Test
    public void redisNonAtomicExpiration() {
        verify(new RedisNonAtomicExpirationRule(), """
                class S { RedisTemplate redis; void run(String key){ redis.opsForValue().set(key,value); redis.expire(key,ttl); } }
                """, """
                class S { RedisTemplate redis; void run(String key){ redis.opsForValue().set(key,value,ttl); } }
                """);
    }
}
