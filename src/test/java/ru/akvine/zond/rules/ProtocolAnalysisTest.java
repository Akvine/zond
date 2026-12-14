package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.*;
import ru.akvine.zond.rules.logical.*;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class ProtocolAnalysisTest {
    @Test public void constructorCallsHelper() {
        String code = """
                @Service class S {
                    @Autowired Client client;
                    S() { init(); }
                    void init() { client.connect(); }
                }
                """;
        verify(new BeanDependencyBeforeInjectionRule(), code, code.replace("S() { init(); }","@PostConstruct void start() { init(); }"));
    }

    @Test public void explicitAdviceOrder() {
        String code = """
                @Configuration @EnableRetry(order=20) @EnableTransactionManagement(order=10) class Config {}
                @Service class Store {
                    EntityManager em;
                    @Transactional @Retryable public void add(Order o) { em.persist(o); }
                }
                """;
        verify(new RetryAdviceInsideTransactionRule(), code, code.replace("order=10","order=30"));
    }

    @Test public void circularProperty() {
        String code = """
                @Component class S { @Value("${service.url}") String url; }
                @@application.properties
                service.url=${gateway.url}
                gateway.url=${service.url}
                """;
        verify(new CircularPropertyReferenceRule(), code, code.replace("gateway.url=${service.url}", "gateway.url=localhost"));
    }

    @Test public void transactionAcrossMethodBoundary() {
        String code = """
                class S {
                    void finish(EntityTransaction t) { t.commit(); }
                    void save(EntityTransaction tx) { tx.begin(); finish(tx); tx.commit(); }
                }
                """;
        verify(new InvalidTransactionTransitionRule(), code, code.replace("finish(tx);", "finish(tx); tx.begin();"));
        String chained="""
                class S { void run(EntityManager em) {
                    em.getTransaction().begin();
                    var tx=em.getTransaction();
                    tx.commit();
                    em.getTransaction().rollback();
                } }
                """;
        verify(new InvalidTransactionTransitionRule(), chained, chained.replace("tx.commit();",""));
    }

    @Test public void stateAndParameterGuards() {
        String code = """
                class S {
                    void save(EntityTransaction tx,boolean active) {
                        if(active) tx.begin();
                        if(active) tx.begin();
                        tx.commit();
                        if(tx.isActive()) tx.rollback();
                    }
                }
                """;
        verify(new InvalidTransactionTransitionRule(), code, code.replaceFirst("if\\(active\\)", "if(!active)"));
        String local="""
                class Job { ThreadLocal<String> tenant;
                    @Async public void work(boolean enabled) {
                        if(enabled) tenant.set("value");
                        if(!enabled) tenant.remove();
                    }
                }
                """;
        verify(new WorkerThreadLocalLeakRule(), local, local.replace("!enabled","enabled"));
    }

    @Test public void managedAlias() {
        String code = """
                @Entity class Customer { String name; void setName(String name) {this.name=name;} }
                @Service class S {
                    EntityManager em;
                    @Transactional public void save() {
                        Customer c = em.find(Customer.class,1L);
                        Customer alias = c;
                        alias.setName("new");
                        em.detach(c);
                    }
                }
                """;
        verify(new DiscardedManagedChangeRule(), code, code.replace("em.detach(c)", "em.flush(); em.detach(c)"));
    }

    @Test public void deferredQuery() {
        String code = """
                @Entity class Customer { String name; }
                @Service class S {
                    EntityManager em;
                    @Transactional public void save() {
                        em.setFlushMode(FlushModeType.COMMIT);
                        Customer c = em.find(Customer.class,1L);
                        c.name="new";
                        em.createQuery("select c from Customer c where c.name='new'").getResultList();
                    }
                }
                """;
        verify(new QueryBeforeExplicitFlushRule(), code, code.replace("em.createQuery", "em.flush(); em.createQuery"));
        String perQuery=code.replace("em.setFlushMode(FlushModeType.COMMIT);","")
                .replace(".getResultList()",".setFlushMode(FlushModeType.COMMIT).getResultList()");
        verify(new QueryBeforeExplicitFlushRule(), perQuery,
                code.replace(".getResultList()",".setFlushMode(FlushModeType.AUTO).getResultList()"));
    }

    @Test public void migrationHistory() {
        String code = """
                interface Orders { @Query(value="select o.price from orders o", nativeQuery=true) Object all(); }
                @@src/main/resources/db/migration/V1__init.sql
                CREATE TABLE orders (id BIGINT, price INT);
                @@src/main/resources/db/migration/V2__rename.sql
                ALTER TABLE orders RENAME COLUMN price TO amount;
                """;
        verify(new ObsoleteSqlColumnRule(), code, code.replace("o.price","o.amount"));
        verify(new UnknownSqlColumnRule(), code.replace("o.price","o.typo"), code);
    }

    @Test public void demand() {
        String code = "class S { void f(Subscription s) { s.request(-1L); } }";
        verify(new InvalidReactiveDemandRule(), code, code.replace("-1L","1L"));
        verify(new InvalidReactiveDemandRule(),code.replace("-1L","Integer.MAX_VALUE+1"),
                code.replace("-1L","Integer.MAX_VALUE+1L"));
        String guard="class S { void f(Subscription s,long n) { if(n<1) s.request(n); } }";
        verify(new InvalidReactiveDemandRule(),guard,guard.replace("n<1","n>0"));
        verify(new InvalidReactiveDemandRule(),code,code.replace("s.request(-1L)","long n=0; n++; s.request(n)"));
    }

    @Test public void rollback() {
        String code = """
                @Service class S {
                    RestTemplate client;
                    @Transactional public void buy() {
                        client.postForObject("/items",1,String.class);
                        throw new IllegalStateException();
                    }
                }
                """;
        verify(new RemoteEffectAfterRollbackRule(), code, code.replace("throw", "compensate(); throw"));
        String guarded=code.replace("buy()", "buy(boolean active)").replace("client.post","if(active) client.post")
                .replace("throw new", "if(active) throw new");
        verify(new RemoteEffectAfterRollbackRule(),guarded,guarded.replace("if(active) throw","if(!active) throw"));
    }

    @Test public void kafkaOffset() {
        String code = """
                class S { @KafkaListener(topics="in") void handle(KafkaConsumer consumer) {
                    consumer.commitSync();
                    debit();
                } }
                """;
        verify(new KafkaOffsetBeforeProcessingRule(), code,
                code.replace("consumer.commitSync();","").replace("debit();","debit(); consumer.commitSync();"));
    }

    @Test public void cacheAfterRollbackOnly() {
        String code = """
                @Service class S {
                    @CachePut("items") @Transactional public int save() {
                        TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                        return 1;
                    }
                }
                """;
        verify(new CachePutOnRollbackRule(), code, code.replace("return 1;", "throw new IllegalStateException();"));
    }

    @Test public void clientServerContract() {
        String code = """
                @FeignClient("orders") interface Client {
                    @GetMapping("/orders/{id}") String get(@PathVariable("id") int id);
                }
                @RestController class Server {
                    @GetMapping("/orders/{orderId}") String get(@PathVariable("orderId") int id, @RequestParam("lang") String lang) { return ""; }
                }
                """;
        verify(new RestClientContractMismatchRule(), code, code.replace("@RequestParam(\"lang\")","@RequestParam(value=\"lang\",required=false)"));
    }

    @Test public void nestedMapping() {
        String code = """
                @Data class User { Address address; }
                @Data class Address { String city; }
                @Data class Dto { String place; }
                @Mapper interface Mapper { @Mapping(target="place",source="address.town") Dto map(User user); }
                """;
        verify(new InvalidMappingPathRule(), code, code.replace("town","city"));
    }

    @Test public void standardPreconditions() {
        String code = "class S { void f() { Objects.checkFromIndexSize(1,2147483647,2147483647); } }";
        verify(new InvalidLibraryArgumentRule(), code, code.replace("(1,","(0,"));
        String date = "class T { Object d() { return LocalDate.of(2025,2,29); } }";
        verify(new InvalidLibraryArgumentRule(), date, date.replace("2025","2024"));
    }

    @Test public void lockOrderThroughHelper() {
        String code = """
                class S {
                    final Object a=new Object(), b=new Object();
                    void take(Object lock) { synchronized(lock) {} }
                    void one() { synchronized(a) { take(b); } }
                    void two() { synchronized(b) { take(a); } }
                }
                """;
        verify(new CrossMethodLockCycleRule(), code, code.replace("synchronized(b) { take(a);", "synchronized(a) { take(b);"));
        verify(new CrossMethodLockCycleRule(), code, code.replace("void one()", "synchronized void one()")
                .replace("void two()", "synchronized void two()"));
    }

    @Test public void workerWaitsForMonitorHeldByCaller() {
        String code = """
                class S {
                    final Object monitor = new Object();
                    void run(ExecutorService pool) throws Exception {
                        synchronized(monitor) {
                            Future<?> f = pool.submit(() -> { synchronized(monitor) { work(); } });
                            f.get();
                        }
                    }
                }
                """;
        verify(new CrossMethodLockCycleRule(), code, code.replace("f.get();","f.get(10,TimeUnit.SECONDS);"));
    }

    @Test public void workerCleanup() {
        String code = """
                class S {
                    ThreadLocal<String> local = new ThreadLocal<>();
                    void init() { local.set("tenant"); }
                    void work(ExecutorService pool,boolean skip) {
                        pool.submit(() -> { init(); if (skip) return; local.remove(); });
                    }
                }
                """;
        verify(new WorkerThreadLocalLeakRule(), code,
                code.replace("if (skip) return; local.remove();","try { if (skip) return; } finally { local.remove(); }"));
        String helper=code.replace("init() { local.set","init(ThreadLocal<String> arg) { arg.set")
                .replace("init();","init(local);");
        verify(new WorkerThreadLocalLeakRule(), helper, helper.replace("if (skip) return;",""));
    }

    @Test public void subtaskJoin() {
        String code = """
                class S { Object run(boolean wait) throws Exception {
                    try (var scope = new StructuredTaskScope<>()) {
                        var handle = scope.fork(() -> 1);
                        if (wait) scope.join();
                        return handle.get();
                    }
                } }
                """;
        verify(new PrematureSubtaskResultRule(), code, code.replace("if (wait) ",""));
    }

    @Test public void casResult() {
        String code = """
                class S { AtomicInteger a; void inc() {
                    int old=a.get();
                    a.compareAndSet(old,old+1);
                } }
                """;
        verify(new IgnoredCompareAndSetRule(), code, code.replace("a.compareAndSet", "boolean success=a.compareAndSet"));
    }

    @Test public void splitMapOperation() {
        String code = """
                class S { ConcurrentMap<String,String> map; void save(String k) {
                    String before=map.get(k);
                    if (before==null) map.put(k,"missing");
                } }
                """;
        verify(new SplitConcurrentMapActionRule(), code, code.replace("map.put(", "map.putIfAbsent("));
    }

    @Test public void abaBetweenReadAndCas() {
        String code = """
                class S { AtomicReference<Object> ref; boolean update(ExecutorService pool,Object next) {
                    Object old = ref.get();
                    pool.submit(() -> {ref.set(new Object()); ref.set(old);});
                    return ref.compareAndSet(old,next);
                } }
                """;
        verify(new AtomicReferenceAbaRule(), code, code.replace("ref.set(old);",""));
        verify(new AtomicReferenceAbaRule(), code, code.replace("ref.set(new Object()); ref.set(old);",
                "if (next==null) ref.set(new Object()); else ref.set(old);"));
    }
}
