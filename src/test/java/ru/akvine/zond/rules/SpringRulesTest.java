package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.LazyInjectionRule;
import ru.akvine.zond.rules.codesmell.ManualRepositoryCreationRule;
import ru.akvine.zond.rules.codesmell.ManualServiceCreationRule;
import ru.akvine.zond.rules.concurrency.AsyncVoidRule;
import ru.akvine.zond.rules.concurrency.AsyncWithoutExecutorRule;
import ru.akvine.zond.rules.concurrency.ScheduledWithoutLockRule;
import ru.akvine.zond.rules.logical.CacheableSelfInvocationRule;
import ru.akvine.zond.rules.logical.RetryableSelfInvocationRule;
import ru.akvine.zond.rules.logical.TransactionalOnFinalRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.resources.TransactionalFileIoRule;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Правила jr:54 - jr:65: работа со Spring
 */
class SpringRulesTest {

    @Test
    public void asyncWithoutExecutor() {
        assertThat(RuleTests.lines(new AsyncWithoutExecutorRule(), """
                class Sample {
                    @Async
                    public void first() {}
                    @Async("mailExecutor")
                    public void second() {}
                    @Async(value = "mailExecutor")
                    public void third() {}
                    @Async("")
                    public void fourth() {}
                    public void plain() {}
                }
                @Async
                class Whole {
                }
                """)).containsExactly(2, 8, 12);
    }

    @Test
    public void lazyOnInjectedDependency() {
        List<Violation> violations = RuleTests.check(new LazyInjectionRule(), """
                @Service
                class Sample {
                    @Lazy
                    @Autowired
                    private OtherService other;
                    @Lazy
                    private Cache cache;
                    Sample(@Lazy PaymentService payments, OrderService orders) {}
                    @Autowired
                    void setMailer(@Lazy Mailer mailer) {}
                    void process(@Lazy Mailer mailer) {}
                }
                @Lazy
                @Component
                class Heavy {
                }
                @Service
                class OtherService {
                    @Autowired
                    private Sample sample;
                }
                @Service
                class PaymentService {
                    private final OrderService orders;
                    PaymentService(OrderService orders) {}
                }
                @Service
                class OrderService {
                    private final Sample sample;
                    OrderService(Sample sample) {}
                }
                @Service
                class Mailer {
                    @Autowired
                    private Sample sample;
                }
                @Service
                class Cache {
                }
                """);

        assertThat(violations).extracting(Violation::line).containsExactly(3, 8, 10);
        assertThat(violations.get(0).message()).contains("'other'", "Sample -> OtherService -> Sample");
        assertThat(violations.get(1).message()).contains("'payments'", "Sample -> PaymentService -> OrderService -> Sample");
    }

    @Test
    public void lazyWithoutCycleIsNotReported() {
        // @Lazy на тяжелом клиенте: он не зависит от Sample, цикла нет - бин просто создается при первом обращении
        assertThat(RuleTests.check(new LazyInjectionRule(), """
                @Service
                class Sample {
                    @Lazy
                    @Autowired
                    private ReportClient client;
                }
                @Service
                class ReportClient {
                }
                """)).isEmpty();
    }

    @Test
    public void cacheableSelfInvocation() {
        List<Violation> violations = RuleTests.check(new CacheableSelfInvocationRule(), """
                class Sample {
                    public User load(Long id) {
                        return findUser(id);
                    }
                    public void refresh(Long id) {
                        this.evict(id);
                        other.findUser(id);
                        helper(id);
                    }
                    @Cacheable("users")
                    public User findUser(Long id) { return null; }
                    @CacheEvict("users")
                    public void evict(Long id) {}
                    private void helper(Long id) {}
                }
                """);

        assertThat(violations).extracting(Violation::line).containsExactly(3, 6);
        assertThat(violations.get(0).message()).contains("@Cacheable", "'findUser'", "'load'");
        assertThat(violations.get(1).message()).contains("@CacheEvict");
    }

    @Test
    public void retryableSelfInvocation() {
        List<Violation> violations = RuleTests.check(new RetryableSelfInvocationRule(), """
                class Sample {
                    public void run() {
                        send("a");
                        client.send("a");
                    }
                    @Retryable(maxAttempts = 3)
                    public void send(String message) {}
                }
                """);

        assertThat(violations).extracting(Violation::line).containsExactly(3);
        assertThat(violations.get(0).message()).contains("@Retryable", "повторных попыток не будет");
    }

    @Test
    public void httpCallInsideTransaction() {
        List<Violation> violations = RuleTests.check(new TransactionalHttpCallRule(), """
                class Sample {
                    @Transactional
                    public void pay(Order order) {
                        repository.save(order);
                        restTemplate.postForObject(url, order, String.class);
                        paymentClient.charge(order);
                        webClient.get().uri(url).retrieve().bodyToMono(String.class).block();
                    }
                    public void notTransactional(Order order) {
                        restTemplate.postForObject(url, order, String.class);
                    }
                    @Transactional
                    public void clean(Order order) {
                        repository.save(order);
                    }
                }
                """);

        assertThat(violations).extracting(Violation::line).containsExactly(5, 6, 7);
        assertThat(violations.get(0).message()).contains("restTemplate.postForObject", "'pay'");
    }

    @Test
    public void fileIoInsideTransaction() {
        assertThat(RuleTests.lines(new TransactionalFileIoRule(), """
                @Transactional
                class Sample {
                    public void export(Path path, MultipartFile upload) throws IOException {
                        Files.writeString(path, "data");
                        InputStream in = new FileInputStream("a.txt");
                        upload.transferTo(path);
                        repository.save(entity);
                    }
                    void notPublic(Path path) throws IOException {
                        Files.writeString(path, "data");
                    }
                }
                """)).containsExactly(4, 5, 6);
    }

    @Test
    public void transactionalOnFinal() {
        List<Violation> violations = RuleTests.check(new TransactionalOnFinalRule(), """
                class Sample {
                    @Transactional
                    public final void save() {}
                    @Transactional
                    public static void staticSave() {}
                    @Transactional
                    public void ok() {}
                }
                @Transactional
                final class Closed {
                    public void save() {}
                }
                final class Plain {
                    public void save() {}
                }
                @Transactional
                class Open {
                    public final void locked() {}
                    final void notPublic() {}
                }
                """);

        assertThat(violations).extracting(Violation::line).containsExactly(2, 4, 9, 18);
        assertThat(violations.get(0).message()).contains("final методе 'save'");
        assertThat(violations.get(1).message()).contains("static методе");
        assertThat(violations.get(2).message()).contains("final классе 'Closed'");
    }

    @Test
    public void manualServiceCreation() {
        assertThat(RuleTests.lines(new ManualServiceCreationRule(), """
                @Service
                class Sample {
                    void run() {
                        OrderService orders = new OrderService(repository);
                        PaymentService payments = new PaymentServiceImpl();
                        Helper helper = new Helper();
                        LocalService local = new LocalService();
                        CompletionService<String> completion = new ExecutorCompletionService<>(executor);
                    }
                }
                class LocalService {
                }
                @Configuration
                class Config {
                    @Bean
                    OrderService orderService() {
                        return new OrderService(null);
                    }
                }
                """)).containsExactly(4, 5);
    }

    @Test
    public void manualRepositoryCreation() {
        assertThat(RuleTests.lines(new ManualRepositoryCreationRule(), """
                class Sample {
                    void run() {
                        UserRepository users = new UserRepository();
                        OrderDao orders = new OrderDaoImpl(dataSource);
                        List<String> list = new ArrayList<>();
                    }
                }
                class SampleTest {
                    @Test
                    void works() {
                        UserRepository users = new UserRepository();
                    }
                }
                """)).containsExactly(3, 4);
    }

    @Test
    public void repositoryCallInLoop() {
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), """
                class Sample {
                    void run(List<Long> ids) {
                        for (Long id : ids) {
                            userRepository.findById(id);
                        }
                        ids.forEach(id -> orderDao.delete(id));
                        List<User> users = ids.stream().map(id -> userRepository.findById(id)).toList();
                        int i = 0;
                        while (i < 10) {
                            this.userRepository.save(user);
                            i++;
                        }
                        for (User user : userRepository.findAll()) {
                            process(user);
                        }
                        userRepository.findAllById(ids);
                        for (Long id : ids) {
                            service.load(id);
                            NAME_REPOSITORY.matcher(id);
                        }
                        executor.submit(() -> userRepository.findAll());
                    }
                }
                """)).containsExactly(4, 6, 7, 10);
    }

    @Test
    public void scheduledWithoutLock() {
        assertThat(RuleTests.lines(new ScheduledWithoutLockRule(), """
                class Sample {
                    @Scheduled(fixedRate = 1000)
                    public void sync() {}
                    @Scheduled(cron = "0 0 * * * *")
                    @SchedulerLock(name = "report")
                    public void report() {}
                    @Scheduled(fixedDelay = 1000)
                    public synchronized void guarded() {}
                    @Scheduled(fixedDelay = 1000)
                    public void withFlag() {
                        if (!running.compareAndSet(false, true)) {
                            return;
                        }
                    }
                    public void plain() {}
                }
                """)).containsExactly(2);
    }

    @Test
    public void asyncVoid() {
        assertThat(RuleTests.lines(new AsyncVoidRule(), """
                class Sample {
                    @Async
                    public void send() {}
                    @Async
                    public CompletableFuture<String> load() { return null; }
                    public void plain() {}
                }
                @Async
                class Whole {
                    public void first() {}
                    public String second() { return null; }
                    void notPublic() {}
                }
                """)).containsExactly(2, 10);
    }
}
