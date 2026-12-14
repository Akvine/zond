package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.AsyncMutableArgumentRule;
import ru.akvine.zond.rules.concurrency.ConcurrentEntityManagerAccessRule;
import ru.akvine.zond.rules.concurrency.ConcurrentMapMutableValueRule;
import ru.akvine.zond.rules.concurrency.ExecutorSelfDeadlockRule;
import ru.akvine.zond.rules.concurrency.FutureTimeoutDoesNotStopWorkRule;
import ru.akvine.zond.rules.concurrency.LockScopeMismatchRule;
import ru.akvine.zond.rules.concurrency.ThreadPoolStarvationRule;
import ru.akvine.zond.rules.exceptions.CompletableFutureExceptionLostRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterpriseConcurrencyRulesTest {
    @Test
    public void executorSelfDeadlock() {
        verify(new ExecutorSelfDeadlockRule(), """
                class S { ExecutorService pool=Executors.newSingleThreadExecutor(); void run(){ pool.submit(() -> { Future<String> f=pool.submit(this::load); return f.get(); }); } }
                """, """
                class S { ExecutorService pool=Executors.newSingleThreadExecutor(); void run(){ pool.submit(() -> { Future<String> f=pool.submit(this::load); return f.get(1,TimeUnit.SECONDS); }); } }
                """);
    }

    @Test
    public void threadPoolStarvation() {
        verify(new ThreadPoolStarvationRule(), """
                class S { ExecutorService pool=Executors.newFixedThreadPool(3); void run(){ pool.submit(() -> { Future<String> f=pool.submit(this::load); return f.get(); }); } }
                """, """
                class S { ExecutorService pool=Executors.newFixedThreadPool(3); void run(){ pool.submit(() -> { Future<String> f=other.submit(this::load); return f.get(); }); } }
                """);
    }

    @Test
    public void completableFutureExceptionLost() {
        verify(new CompletableFutureExceptionLostRule(), """
                class S { void run(CompletableFuture<String> f){ f.thenAccept(this::save); f.join(); } }
                """, """
                class S { void run(CompletableFuture<String> f){ f.thenAccept(this::save).join(); } }
                """);
    }

    @Test
    public void futureTimeoutDoesNotStopWork() {
        verify(new FutureTimeoutDoesNotStopWorkRule(), """
                class S { ExecutorService pool; OrderRepository repo; void run(){ var f=pool.submit(() -> repo.save(order)); try { f.get(5, SECONDS); } catch(TimeoutException e){ repo.save(order); } } }
                """, """
                class S { ExecutorService pool; OrderRepository repo; void run(){ var f=pool.submit(() -> repo.save(order)); try { f.get(5, SECONDS); } catch(TimeoutException e){ log(e); } } }
                """);
    }

    @Test
    public void asyncMutableArgument() {
        verify(new AsyncMutableArgumentRule(), """
                class S { ExecutorService pool; void run(List<Order> orders){ var f=pool.submit(() -> send(orders)); orders.clear(); } }
                """, """
                class S { ExecutorService pool; void run(List<Order> orders){ var f=pool.submit(() -> send(orders)); f.get(); orders.clear(); } }
                """);
    }

    @Test
    public void concurrentEntityManagerAccess() {
        verify(new ConcurrentEntityManagerAccessRule(), """
                class S { ExecutorService pool; void run(EntityManagerFactory factory){ var em=factory.createEntityManager(); var f=pool.submit(() -> em.persist(order)); em.clear(); } }
                """, """
                class S { ExecutorService pool; void run(EntityManagerFactory factory){ var em=factory.createEntityManager(); var f=pool.submit(() -> em.persist(order)); f.get(); em.clear(); } }
                """);
    }

    @Test
    public void lockScopeMismatch() {
        verify(new LockScopeMismatchRule(), """
                class S { int count; void inc(){ synchronized(a){ count++; } } void dec(){ synchronized(b){ count--; } } }
                """, """
                class S { int count; void inc(){ synchronized(a){ count++; } } void dec(){ synchronized(a){ count--; } } }
                """);
    }

    @Test
    public void concurrentMapMutableValue() {
        verify(new ConcurrentMapMutableValueRule(), """
                class S { Map<Long,List<Order>> map=new ConcurrentHashMap<>(); void put(){ map.computeIfAbsent(id,k -> new ArrayList<>()).add(order); } }
                """, """
                class S { Map<Long,List<Order>> map=new ConcurrentHashMap<>(); void put(){ map.computeIfAbsent(id,k -> new CopyOnWriteArrayList<>()).add(order); } }
                """);
    }
}
