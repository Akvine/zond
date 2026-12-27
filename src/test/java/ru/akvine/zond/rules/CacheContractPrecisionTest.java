package ru.akvine.zond.rules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.cache.annotation.AnnotationCacheOperationSource;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.cache.interceptor.CacheInterceptor;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Сверка предпосылок статических правил с исполнением через прокси из зависимостей проекта. */
public class CacheContractPrecisionTest {
    private final Prices target = new Prices();
    private Prices prices;

    @BeforeEach
    public void intercept() {
        CacheInterceptor interceptor = new CacheInterceptor();
        interceptor.setBeanFactory(new DefaultListableBeanFactory());
        interceptor.setCacheManager(new ConcurrentMapCacheManager());
        interceptor.setCacheOperationSource(new AnnotationCacheOperationSource());
        interceptor.afterPropertiesSet();
        interceptor.afterSingletonsInstantiated();
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(interceptor);
        prices = (Prices) factory.getProxy();
    }

    @Test
    public void validatesTheDeclarationEvenIfUnlessAlwaysReturnsFalse() {
        assertThatThrownBy(() -> prices.invalid("A")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sync");
        assertThatThrownBy(() -> prices.multiple("A")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sync");
        assertThatThrownBy(() -> prices.combined("A")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sync");
        assertThat(prices.valid("A")).isEqualTo("A");
    }

    @Test
    public void missingEntryIsCachedAndUnlessSeesTheUnwrappedValue() {
        assertThat(prices.current("A")).isEmpty();
        assertThat(prices.nonEmpty("A")).isEmpty();
        prices.create("A", "v1");
        assertThat(prices.current("A")).isEmpty();
        assertThat(prices.nonEmpty("A")).contains("v1");
        prices.clear("A");
        assertThat(prices.current("A")).contains("v1");
    }

    @Test
    public void keyContainingAllArgumentsDoesNotEnsurePerInvocationChecks() {
        prices.checked("A", "eu");
        prices.checked("A", "eu");
        assertThat(target.calls).hasValue(1);
        prices.checked("A", "us");
        assertThat(target.calls).hasValue(2);
    }

    @Test
    public void lateReaderRepopulatesOldValueAfterInvalidation() throws Exception {
        prices.create("A", "v1");
        FutureTask<String> reader = new FutureTask<>(() -> prices.slow("A"));
        Thread worker = Thread.ofPlatform().daemon().name("price-reader").start(reader);
        try {
            assertThat(target.loaded.await(5, TimeUnit.SECONDS)).isTrue();
            prices.replace("A", "v2");
        } finally {
            target.release.countDown();
            worker.join(5000);
        }
        assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo("v1");
        assertThat(target.slow("A")).isEqualTo("v2");
        assertThat(prices.slow("A")).isEqualTo("v1");
    }

    public static class Prices {
        private final CountDownLatch loaded = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();
        private volatile String price;

        @Cacheable(value = "sync", sync = true, unless = "false")
        public String invalid(String sku) {
            return sku;
        }

        @Cacheable(value = {"a", "b"}, sync = true)
        public String multiple(String sku) {
            return sku;
        }

        @Cacheable(value = "one", sync = true)
        @CachePut("two")
        public String combined(String sku) {
            return sku;
        }

        @Cacheable(value = "sync", sync = true, condition = "#p0 != null")
        public String valid(String sku) {
            return sku;
        }

        @Cacheable("current")
        public Optional<String> current(String sku) {
            return Optional.ofNullable(price);
        }

        @Cacheable(value = "non-empty", unless = "#result == null")
        public Optional<String> nonEmpty(String sku) {
            return Optional.ofNullable(price);
        }

        public void create(String sku, String amount) {
            price = amount;
        }

        @CacheEvict("current")
        public void clear(String sku) {
        }

        @Cacheable("checks")
        public String checked(String sku, String country) {
            calls.incrementAndGet();
            return sku;
        }

        @Cacheable("slow")
        public String slow(String sku) throws InterruptedException {
            String result = price;
            loaded.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Нет сигнала от второго потока");
            }
            return result;
        }

        @CacheEvict(value = "slow", key = "#p0")
        public void replace(String sku, String amount) {
            price = amount;
        }
    }
}
