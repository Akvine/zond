package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.concurrency.LockOrderInversionRule;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;
import ru.akvine.zond.rules.resources.UnclosedResourceRule;

import java.util.List;
import java.util.Map;
import java.util.Set;

class PrecisionStagesTest {
    private List<Integer> lines(Kind kind, String code) {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java", "import java.util.*; class Sample {\n" + code + "}"));
        return FlowAnalysis.of(sources).findings(Set.of(kind)).stream()
                .map(f -> f.finding().node().getBegin().orElseThrow().line - 1).sorted().toList();
    }

    @Test
    public void newObjectResolvesPolymorphicCall() {
        assertThat(lines(DIVISION_BY_ZERO, """
                interface Policy { int adjust(int n); }
                static class A implements Policy { public int adjust(int n) { return n - 5; } }
                static class B implements Policy { public int adjust(int n) { return n + 5; } }
                int bad() { Policy x = new A(); Policy p = x; return 10 / p.adjust(5); }
                int safe() { Policy p = new B(); return 10 / p.adjust(5); }
                int either(boolean b) { Policy p = b ? new A() : new B(); return 10 / p.adjust(5); }
                """)).containsExactly(4);
    }

    @Test
    public void aliasPointsAtTheObjectUntilReassigned() {
        assertThat(lines(NULL_DEREFERENCE, """
                static class Box { String name; }
                int bad() { Box b = new Box(); Box a = b; a.name = null; return b.name.length(); }
                int other() { Box b = new Box(); Box a = b; a = new Box(); a.name = null; return b.name.length(); }
                int maybe(boolean flag) { Box a = new Box(); Box b = new Box(); Box c = flag ? a : b;
                    c.name = null; return b.name.length(); }
                """)).containsExactly(2);
    }

    @Test
    public void predicatesTransferBoundsInBothDirections() {
        assertThat(lines(DIVISION_BY_ZERO, """
                boolean zero(int n) { return n == 0; }
                int safe(int n) { if (zero(n)) return 0; return 12 / n; }
                int bad(int n) { if (!zero(n)) return 0; return 12 / n; }
                boolean changes(int n) { n = 0; return n == 0; }
                int unknown(int n) { if (changes(n)) return 12 / n; return 0; }
                """)).containsExactly(3);
    }

    @Test
    public void objectEffectsAndPureReads() {
        assertThat(lines(NULL_DEREFERENCE, """
                static class Box { String name; }
                void erase(Box arg) { Box alias = arg; alias.name = null; }
                void observe(Box arg) { String ignored = arg.name; }
                int read(Box b) { erase(b); observe(b); return b.name.length(); }
                int changed(Box b) { erase(b); b.name = "ok"; return b.name.length(); }
                """)).containsExactly(4);
    }

    @Test
    public void linearExpressionsUseSafeIntegerBounds() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int plus(int n) { if (n >= 1 && n <= 100 && n + 1 == 5) return 7 / (n - 4); return 0; }
                int times(int n) { if (n > -8 && n < 8 && 12 - 2*n == 4) return 7 / (n - 4); return 0; }
                int wrap(int n) { if (n * 2 == 8) return 1 / (n - 4); return 0; }
                """)).containsExactly(1, 2);
    }

    @Test
    public void preciseCollectionSizesAndAliases() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run() {
                    var items = new ArrayList<Integer>();
                    var alias = items;
                    alias.add(10);
                    if (items.isEmpty()) return 0;
                    return 12 / (items.get(0) - 10);
                }
                """)).containsExactly(6);
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int bad() { return List.of("a","b").get(2).length(); }
                int good() { return List.of("a","b").get(1).length(); }
                """)).containsExactly(1);
    }

    @Test
    public void stringAlternativesAndKnownDelimiter() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                void run() {
                    for (String x : Set.of("a.A", "b.B")) log(x.substring(0,x.lastIndexOf('.')));
                    String name = "only";
                    log(name.substring(0,name.lastIndexOf('.')));
                }
                """)).containsExactly(4);
    }

    @Test
    public void streamsOptionalsAndAsynchronousValues() {
        assertThat(lines(EMPTY_OPTIONAL, """
                Object x() { return Optional.ofNullable((String)null).get(); }
                Object y() { return List.of(1,2).stream().filter(n -> n > 3).findFirst().get(); }
                Object z() { return List.of(1,2).stream().filter(n -> n > 1).findFirst().get(); }
                """)).containsExactly(1, 2);
        assertThat(lines(DIVISION_BY_ZERO, """
                int list() { return 1 / List.of(1,2).stream().map(n -> n - 1).findFirst().orElse(2); }
                int future() { return 1 / CompletableFuture.completedFuture(2).thenApply(n -> n - 2).join(); }
                int reactive() { return 1 / Mono.just(3).map(n -> n - 3).block(); }
                int flat() { return 1 / Stream.of(3).flatMap(n -> Stream.of(n - 3)).findFirst().get(); }
                """)).containsExactly(1, 2, 3, 4);
    }

    @Test
    public void versionedExpressionsOnlyUseReachingDefinitions() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int bad(int n) { if (n<0 || n>100) return 0; int k=n+1; if(k==5) return 1/(n-4); return 0; }
                int changed(int n) { if(n<0 || n>100) return 0; int k=n+1; n++; if(k==5) return 1/(n-4); return 0; }
                int merged(int n, boolean b) { if(n<0 || n>100) return 0; int k=n+1; if(b) k=5;
                    if(k==5) return 1/(n-4); return 0; }
                """)).containsExactly(1);
    }

    @Test
    public void transfersThroughThrowCatchFinallyAndBreak() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int caught() { int d=1; try { d=0; throw new IllegalArgumentException(); }
                    catch (IllegalArgumentException | IllegalStateException e) { return 1/d; } }
                int reset() { int d=1; try { d=2; } finally { d=0; } return 1/d; }
                int override() { try { return 1; } finally { return 0; } }
                int test() { return 1/override(); }
                int loop() { int d=1; while(true) { try { break; } finally { d=0; } } return 1/d; }
                int safe() { int d=0; try { d=0; } finally { d=1; } return 1/d; }
                """)).containsExactly(2, 3, 5, 6);
    }

    @Test
    public void springInjectionResolvesQualifiedPrimaryAndAmbiguousImplementations() {
        assertThat(lines(DIVISION_BY_ZERO, """
                interface Policy { int divisor(); }
                @Service("zero") static class First implements Policy { public int divisor() { return 0; } }
                @Service @Primary static class Second implements Policy { public int divisor() { return 1; } }
                @Service static class Client {
                    @Autowired @Qualifier("zero") Policy selected;
                    int bad() { return 1/selected.divisor(); }
                    int unknown(Policy arg) { return 1/arg.divisor(); }
                }
                @Service @RequiredArgsConstructor static class Auto {
                    private final Policy policy;
                    int safe() { return 1/policy.divisor(); }
                    int bad() { return 1/(policy.divisor()-1); }
                }
                """)).containsExactly(6, 12);
    }

    @Test
    public void validationNeedsAnActiveProxyAndDefaultGroup() {
        assertThat(lines(DIVISION_BY_ZERO, """
                @Validated @Service static class Api {
                    public int validated(@Min(4) @Max(4) int n) { return 1/(n-4); }
                    public int direct(@Min(4) @Max(4) int n) { return 1/(n-4); }
                    public int forward(int n) { return direct(n); }
                    public int grouped(@Min(value=4,groups=A.class) @Max(4) int n) { return 1/(n-4); }
                }
                int plain(@Min(4) @Max(4) int n) { return 1/(n-4); }
                """)).containsExactly(2);
    }

    @Test
    public void entityGraphIsSpecificToRelationAndSelfInvocationBypassesProxy() {
        assertThat(RuleTests.lines(new ru.akvine.zond.rules.logical.LazyAccessOutsideTransactionRule(), """
                @Entity class Job { @OneToMany List<Task> tasks; @OneToMany List<Event> events; }
                interface JobRepository extends JpaRepository<Job,Long> {
                    @EntityGraph(attributePaths={"tasks.detail"}) Job findByName(String name);
                    @Query("select j from Job j join fetch j.events") Job findByCode(String code);
                }
                @Service class Jobs {
                    JobRepository jobRepository;
                    int count() { Job job = jobRepository.findByName("x");
                        return job.getTasks().size()
                           + job.getEvents().size(); }
                    @Transactional public int load() { Job job = jobRepository.findByCode("x");
                        return job.getEvents().size()
                           + job.getTasks().size(); }
                    int self() { return this.load(); }
                }
                """)).containsExactly(10, 13);
    }

    @Test
    public void resourceOwnershipFollowsAliasesBranchesAndContracts() {
        assertThat(RuleTests.lines(new UnclosedResourceRule(), """
                class IO {
                    @MustBeClosed InputStream open() { return external.open(); }
                    void borrow(@WillNotClose InputStream r) { external.inspect(r); }
                    void own(@WillClose InputStream r) {}
                    void leaks(boolean b) throws Exception {
                        FileReader in = new FileReader("a"); Reader alias = in; if (b) alias.close();
                        InputStream x = open(); borrow(x);
                        FileReader y = new FileReader("b"); Reader ref = y; ref.read();
                        FileReader z = new FileReader("c"); z = null;
                    }
                    void safe(boolean b) throws Exception {
                        FileReader in = new FileReader("a"); Reader alias = in;
                        if (b) alias.close(); else in.close();
                        InputStream x = open(); own(x);
                        InputStream y = open(); try { if (b) return; } finally { y.close(); }
                    }
                }
                """)).containsExactly(6, 7, 8, 9);
    }

    @Test
    public void locksRespectBranchesAndSynchronousHelpers() {
        assertThat(RuleTests.lines(new LockOrderInversionRule(), """
                class Locks {
                    final Object a = new Object(), b = new Object();
                    Lock x, y;
                    void one() { synchronized(a) { helper(); } }
                    private void helper() { synchronized(b) { work(); } }
                    void two() { synchronized(b) { synchronized(a) { work(); } } }
                    void disjoint(boolean flag) { if(flag) x.lock(); else y.lock(); }
                    void reverse() { y.lock(); x.lock(); }
                    void local() { Object m=new Object(); Object n=new Object(); synchronized(m) { synchronized(n) {} } }
                    void other() { Object m=new Object(); Object n=new Object(); synchronized(n) { synchronized(m) {} } }
                }
                """)).containsExactly(6);
    }

    @Test
    public void contextCarriesConcreteReceiverAndReturnedAlias() {
        assertThat(lines(DIVISION_BY_ZERO, """
                interface Policy { int adjust(int n); }
                static class A implements Policy { public int adjust(int n) { return n - 5; } }
                static class B implements Policy { public int adjust(int n) { return n + 5; } }
                int forward(Policy p) { return p.adjust(5); }
                int bad() { return 1 / forward(new A()); }
                int safe() { return 1 / forward(new B()); }
                static class Box { int value; }
                Box identity(Box box) { return box; }
                int alias(Box box) { Box copy = identity(box); copy.value = 0; return 1 / box.value; }
                """)).containsExactly(5, 9);
    }

    @Test
    public void noInventedOrderForSetsOrLengthForVarargsArrays() {
        String code = """
                int unordered() { return 1 / Set.of(0, 1).stream().findFirst().get(); }
                int array(Integer[] data) { return List.of(data).get(2); }
                int safe() { return List.of(new String[]{"a","b"}).get(1).length(); }
                """;
        assertThat(lines(DIVISION_BY_ZERO, code)).isEmpty();
        assertThat(lines(INDEX_OUT_OF_BOUNDS, code)).isEmpty();
    }

    @Test
    public void exceptionalStateIsSeparateFromNormalContinuation() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run() { int d=1; try { service.call(); d=0; } finally { service.cleanup(); } return 5/d; }
                int noReturn() { int d=0; try { throw new IllegalStateException(); }
                    catch (IllegalArgumentException ex) { return 1/d; } catch(RuntimeException ex) { return 0; } }
                """)).containsExactly(1);
    }

    @Test
    public void generatedBuilderCarriesOnlyExplicitProperties() {
        assertThat(lines(DIVISION_BY_ZERO, """
                @Builder @Getter static class Settings { int count; }
                int bad() { Settings s = Settings.builder().count(0).build(); return 1 / s.getCount(); }
                int direct() { return 1 / Settings.builder().count(0).build().getCount(); }
                int safe() { Settings s=Settings.builder().count(0).count(2).build(); return 1 / s.getCount(); }
                int unknown() { return 1 / Settings.builder().build().getCount(); }
                """)).containsExactly(2, 3);
    }

    @Test
    public void resourceContractsOnAbstractDeclarations() {
        assertThat(RuleTests.lines(new UnclosedResourceRule(), """
                interface Store {
                    @MustBeClosed Reader open();
                    void inspect(@WillNotClose Reader r);
                    void consume(@WillClose Reader r);
                }
                class Client {
                    Store store;
                    void check() {
                        Reader a = store.open(); store.inspect(a);
                        Reader b = store.open(); store.consume(b);
                    }
                }
                """)).containsExactly(9);
    }

    @Test
    public void reentrantLocksNeedMatchingReleases() {
        assertThat(RuleTests.lines(new LockOrderInversionRule(), """
                class Locks {
                    ReentrantLock a, b;
                    void first() { a.lock(); a.lock(); a.unlock(); b.lock(); }
                    void second() { b.lock(); a.lock(); }
                }
                """)).containsExactly(4);
        assertThat(RuleTests.lines(new LockOrderInversionRule(), """
                class Locks {
                    ReentrantLock a, b;
                    void first() { a.lock(); b.lock(); a.lock(); }
                }
                """)).isEmpty();
    }

    @Test
    public void callbackMayWriteFieldsBeforeTheNextStatement() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int divisor;
                int change(int n) { divisor = 1; return n; }
                int read(int n) { return n; }
                int possible(Optional<Integer> value) { divisor=0; value.map(n -> change(n)); return 1/divisor; }
                int pure(Optional<Integer> value) { divisor=0; value.map(n -> read(n)); return 1/divisor; }
                int empty() { divisor=0; Optional.empty().ifPresent(n -> change(1)); return 1/divisor; }
                """)).containsExactly(5, 6);
    }

    @Test
    public void fieldWriteUsesTheActualValueOfAnotherArgument() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static class Box { Integer value; }
                void set(Box box, Integer value) { box.value = value; }
                int bad(Box box) { set(box, 0); return 1 / box.value; }
                int safe(Box box) { set(box, 1); return 1 / box.value; }
                """)).containsExactly(3);
    }
}
