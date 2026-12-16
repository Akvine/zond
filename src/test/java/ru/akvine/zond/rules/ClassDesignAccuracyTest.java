package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.rules.codesmell.ConcreteCollectionFieldRule;
import ru.akvine.zond.rules.codesmell.EffectivelyFinalFieldRule;
import ru.akvine.zond.rules.codesmell.IndependentInnerClassRule;
import ru.akvine.zond.rules.codesmell.NamingConventionRule;
import ru.akvine.zond.rules.codesmell.PackageVisibleFieldRule;
import ru.akvine.zond.rules.codesmell.PublicAbstractConstructorRule;
import ru.akvine.zond.rules.codesmell.RedundantMemberModifierRule;
import ru.akvine.zond.rules.codesmell.TypeParameterShadowingRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ClassDesignAccuracyTest {
    @Test
    public void detectsOnlyModifiersThatAreImplicitForTheirDeclaration() {
        RedundantMemberModifierRule rule = new RedundantMemberModifierRule();
        String code = """
                interface Parser {
                    public interface Handler {}
                    public static class Options {}
                }
                class Container {
                    public static interface Listener {}
                    public static class Worker {}
                    public interface Other {}
                }
                enum Type {
                    NUMBER(8);
                    private Type(int size) {}
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(2, 3, 6, 12);
        String corrected = code.replace("public interface Handler", "interface Handler")
                .replace("public static class Options", "class Options")
                .replace("static interface Listener", "interface Listener").replace("private Type", "Type");
        assertThat(RuleTests.lines(rule, corrected)).isEmpty();
    }

    @Test
    public void checksShadowingOnlyWhereOuterTypeParameterIsInScope() {
        assertThat(RuleTests.lines(new TypeParameterShadowingRule(), """
                class Box<T> {
                    public <T> T[] toArray(T[] array) { return array; }
                    class Entry<T> {}
                    static class Independent<T> {}
                    static <T> T identity(T value) { return value; }
                    public <R> R convert(R value) { return value; }
                }
                interface Parent<T> {
                    class Nested<T> {}
                }
                """)).containsExactly(2, 3);
    }

    @Test
    public void shortGenericNamesRequireExplicitConfiguration() {
        String code = """
                class Reader<DTO> {
                    public <TVisit> TVisit accept(TVisit formatter) { return formatter; }
                    public <T1> T1 copy(T1 input) { return input; }
                }
                """;
        NamingConventionRule rule = new NamingConventionRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        rule.setSettings(RuleSettings.of(Map.of("jr-42.short-type-parameters", "1")));
        assertThat(RuleTests.lines(rule, code)).containsExactly(1, 2);
    }

    @Test
    public void excludesNonAbstractAndReflectiveConstructors() {
        assertThat(RuleTests.lines(new PublicAbstractConstructorRule(), """
                abstract class Job {
                    public Job(Runnable work) {}
                    protected Job() {}
                    @Inject public Job(Service service) {}
                }
                class Task extends Job { public Task() {} }
                """)).containsExactly(2);
    }

    @Test
    public void innerClassesMayUseStaticMembersAndLocalsOfAnonymousImplementations() {
        String code = """
                class Pool {
                    static final int CAPACITY = 3;
                    private String text;
                    private class Entries {
                        private final Object[] items = new Object[CAPACITY];
                        Object read(int i) { return items[i]; }
                    }
                    public class Builder {
                        Runnable make(String text) {
                            return new Runnable() {
                                public void run() { text.length(); }
                            };
                        }
                    }
                }
                """;
        IndependentInnerClassRule rule = new IndependentInnerClassRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(4, 8);
        assertThat(RuleTests.lines(rule, code.replace("private class Entries", "private static class Entries")
                .replace("public class Builder", "public static class Builder"))).isEmpty();
    }

    @Test
    public void outerFieldMethodTypeAndSiblingReferencesPreventStaticConversion() {
        assertThat(RuleTests.lines(new IndependentInnerClassRule(), """
                class Pool<T> {
                    int count;
                    int count() { return count; }
                    class Field { int n = count; }
                    class Method { int n = count(); }
                    class Generic { T item; }
                    class Explicit { Pool<T> owner = Pool.this; }
                    class ViaSibling { Field create() { return new Field(); } }
                    class Factory { Supplier<Field> factory() { return Field::new; } }
                    class External { int n; }
                    External create(Pool<T> p) { return p.new External(); }
                    class UnknownParent extends External { int n; }
                    class Closure { Runnable run() { return () -> count++; } }
                    @Nested class Group { String key; }
                }
                """)).isEmpty();
    }

    @Test
    public void finalRequiresDefiniteAssignmentBeforeAnyRead() {
        assertThat(RuleTests.lines(new EffectivelyFinalFieldRule(), """
                class Ticket {
                    private int id;
                    private int next;
                    private int sequence;
                    private int copy = this.sequence;
                    private int unused;
                    private int counted;
                    Ticket(int id) {
                        this.next = this.next + 1;
                        System.out.println(sequence);
                        this.sequence = 4;
                        this.id = id;
                        unused = 42;
                        counted = 1;
                        System.out.println(this.id);
                    }
                    void step() { (this.counted)++; }
                }
                """)).containsExactly(2);
    }

    @Test
    public void finalRejectsEarlyReturnsAndNestedWriters() {
        assertThat(RuleTests.lines(new EffectivelyFinalFieldRule(), """
                class Job {
                    private int code;
                    private int state = 0;
                    Job(boolean skip) {
                        if (skip) { return; }
                        code = 123;
                    }
                    int result() { return state + code; }
                    class Listener { void change() { Job.this.state = 1; } }
                }
                """)).isEmpty();
    }

    @Test
    public void findsSingleInitializationAcrossDelegationAndOverloads() {
        String code = """
                class Tree {
                    private transient Model model;
                    private String id;
                    private int count;
                    Tree() { this(null); }
                    Tree(Model model) { this.model = model; id = "default"; }
                    Tree(Model model, String id) { this.model = model; this.id = id; }
                    Model model() { return model; }
                    String id() { return id; }
                    void visit() { count++; }
                }
                """;
        EffectivelyFinalFieldRule rule = new EffectivelyFinalFieldRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(2, 3);
        assertThat(RuleTests.lines(rule, code.replace("private transient", "private final transient")
                .replace("private String", "private final String"))).isEmpty();
    }

    @Test
    public void preservesFieldsMappedByGettersWithoutExcludingUnrelatedState() {
        assertThat(RuleTests.lines(new EffectivelyFinalFieldRule(), """
                class Result<T> {
                    private List<T> rows;
                    private String cursor = "";
                    private int limit;
                    Result(List<T> rows, int limit) {
                        this.rows = rows;
                        this.limit = limit;
                    }
                    @com.fasterxml.jackson.annotation.JsonProperty("items")
                    public List<T> getData() { return this.rows; }
                    @XmlAttribute public String getNext() { return cursor; }
                    @Deprecated public int getLimit() { return limit; }
                }
                """)).containsExactly(4);
    }

    @Test
    public void excludesManagedConditionallyAssignedAndExternallyChangedFields() {
        assertThat(RuleTests.lines(new EffectivelyFinalFieldRule(), """
                class Tree {
                    @Autowired private Model injected = new Model();
                    private volatile int count = 0;
                    private String id;
                    private int other;
                    private int overwritten = 1;
                    private String key;
                    Tree(boolean flag) {
                        if (flag) { id = "ok"; }
                        other = 1;
                        key = "x";
                    }
                    Tree() { other = 2; }
                    void reset(Tree tree) { tree.other = 3; overwritten++; }
                }
                @Entity class Row { private String id = "default"; }
                @Data class Dto { private String name = ""; }
                """)).isEmpty();
    }

    @Test
    public void packageVisibilityAdviceTargetsExposedArraysAndMixedConstantFamilies() {
        assertThat(RuleTests.lines(new PackageVisibleFieldRule(), """
                public class Api {
                    float[] values = new float[4];
                    static final String[] KEYS = {};
                    public static final int CODE_SUCCESS = 1;
                    static final int CODE_FAILURE = 2;
                    static final int LOCAL_COUNTER = 3;
                    @VisibleForTesting String[] testOnly;
                    int counter;
                    private byte[] internal;
                }
                interface Constants { int[] IDS = {}; }
                """)).containsExactly(2, 3, 5);
    }

    @Test
    public void collectionAdviceKeepsAtomicOperationsAndRejectsImplementationSpecificUses() {
        String code = """
                import java.util.concurrent.ConcurrentHashMap;
                class Registry {
                    protected ConcurrentHashMap<String,Object> entries;
                    void store(String key, Object next) { entries.putIfAbsent(key, next); }
                }
                """;
        ConcreteCollectionFieldRule rule = new ConcreteCollectionFieldRule();
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(violation ->
                assertThat(violation.message()).contains("ConcurrentMap"));
        assertThat(RuleTests.lines(rule, code.replace("ConcurrentHashMap", "ConcurrentMap"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("putIfAbsent(key, next)", "mappingCount()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("putIfAbsent(key, next)", "contains(next)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("putIfAbsent(key, next)", "keySet(next)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("putIfAbsent(key, next)", "forEach(100L, (k, v) -> {})"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("java.util.concurrent", "example"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("protected", "private"))).isEmpty();
    }
}
