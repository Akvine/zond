package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.UnorderedSharedAccessRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TaskHandoffsTest {
    private static final String WORK = """
            import java.util.concurrent.*;
            class Work {
                int payload;
                void run(ExecutorService pool) throws Exception {
                    %s
                    pool.submit(() -> { payload = 42; %s return null; });
                    %s
                    use(payload);
                }
            }
            """;

    public List<Integer> conflicts(String source) {
        return RuleTests.lines(new UnorderedSharedAccessRule(), source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gate.await();", "if (!gate.await(1,TimeUnit.SECONDS)) {return;}",
            "boolean ready=gate.await(1,TimeUnit.SECONDS); if(!ready){throw new TimeoutException();}",
            "try {gate.await();}catch(InterruptedException ex){throw ex;}"})
    public void successfulHandoffIsRequiredOnEveryContinuingPath(String wait) {
        assertThat(conflicts(WORK.formatted("CountDownLatch gate=new CountDownLatch(1);", "gate.countDown();", wait)))
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"gate.await(1,TimeUnit.SECONDS);", "if (gate.await(1,TimeUnit.SECONDS)) {return;}",
            "try {gate.await();}catch(InterruptedException ex){Thread.currentThread().interrupt();}"})
    public void interruptionAndFalseResultDoNotOrderSubsequentReads(String wait) {
        assertThat(conflicts(WORK.formatted("CountDownLatch gate=new CountDownLatch(1);", "gate.countDown();", wait)))
                .containsExactly(8);
    }

    @Test
    public void aFinallyBlockCanRunBeforeTheWorkerIsDone() {
        String source = WORK.formatted("CountDownLatch gate=new CountDownLatch(1);", "gate.countDown();",
                "try {gate.await();}finally{use(payload);}");
        assertThat(conflicts(source)).containsExactly(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gate.take();", "String result=gate.poll(); if(result==null){return;}",
            "if(gate.poll(5, TimeUnit.SECONDS)==null){throw new TimeoutException();}",
            "BlockingQueue<String> alias=gate; alias.take();"})
    public void elementMustHaveComeFromTheSinglePublisher(String read) {
        String source = WORK.formatted("BlockingQueue<String> gate=new LinkedBlockingQueue<>();",
                "gate.put(\"ready\");", read);
        assertThat(conflicts(source)).isEmpty();
    }

    @Test
    public void otherElementsAndWritesAfterPublicationAreNotProtected() {
        String code = WORK.formatted("BlockingQueue<String> gate=new LinkedBlockingQueue<>();",
                "gate.offer(\"ready\");", "gate.take();");
        assertThat(conflicts(code.replace("gate.take();","gate.poll();"))).containsExactly(8);
        assertThat(conflicts(code.replace("pool.submit", "gate.add(\"other\"); pool.submit"))).containsExactly(8);
        assertThat(conflicts(code.replace("<>();", "<>(List.of(\"before\"));"))).containsExactly(8);
        assertThat(conflicts(code.replace("pool.submit", "publishExternally(gate); pool.submit"))).containsExactly(8);
        assertThat(conflicts(code.replace("return null;", "payload=7; return null;"))).containsExactly(8);
    }

    @Test
    public void barriersSeparateTwoPhasesButNotLaterWrites() {
        String exchange = WORK.formatted("Exchanger<String> gate=new Exchanger<>();",
                "gate.exchange(\"ready\");", "gate.exchange(\"ack\");");
        assertThat(conflicts(exchange)).isEmpty();
        assertThat(conflicts(exchange.replace("return null;", "payload=99;return null;"))).containsExactly(8);
        String barrier = WORK.formatted("CyclicBarrier gate=new CyclicBarrier(2);", "gate.await();", "gate.await();");
        assertThat(conflicts(barrier)).isEmpty();
        assertThat(conflicts(barrier.replace("(2)", "(3)"))).containsExactly(8);
    }

    @Test
    public void timedThreadJoinNeedsPositiveEvidenceOfTermination() {
        String code = """
                class Worker {
                    int payload;
                    void run() throws Exception {
                        Thread worker = new Thread(() -> payload=3);
                        worker.start();
                        worker.join(10L);
                        %s
                        consume(payload);
                    }
                }
                """;
        assertThat(conflicts(code.formatted(""))).containsExactly(8);
        assertThat(conflicts(code.formatted("if(worker.isAlive()){return;}"))).isEmpty();
        assertThat(conflicts(code.formatted("if(!worker.join(Duration.ofSeconds(2))){return;}"))).isEmpty();
        assertThat(conflicts(code.formatted("if(!worker.isAlive()){return;}"))).containsExactly(8);
        String early = code.replace("worker.start();", "boolean alive=worker.isAlive();worker.start();");
        assertThat(conflicts(early.formatted("if(alive){return;}"))).containsExactly(8);
    }
}
