package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.InstanceWritesStaticFieldRule;
import ru.akvine.zond.rules.logical.NonSerializableFieldRule;
import ru.akvine.zond.rules.logical.ReadResolveVisibilityRule;
import ru.akvine.zond.rules.resources.ThreadLocalNotRemovedRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StateRegressionAccuracyTest {
    @Test
    public void detectsSharedStateInOrdinaryAndQualifiedSetters() {
        assertThat(RuleTests.lines(new InstanceWritesStaticFieldRule(), """
                class Config {
                    static String value;
                    void setValue(String next) { value = next; }
                    synchronized void setMode(String next) { Config.value = next; }
                    void setName(String name) { this.value = name; }
                }
                """)).containsExactly(3, 4, 5);
    }

    @Test
    public void ignoresShadowingOtherReceiversAndClassWideLock() {
        assertThat(RuleTests.lines(new InstanceWritesStaticFieldRule(), """
                class Config {
                    static String value;
                    String personal;
                    Config other;
                    static void setDefault(String s) { value = s; }
                    void setValue(String s) { String value; value = s; }
                    void setMode(String s) { synchronized (Config.class) { value = s; } }
                    void setOwn(String s) { personal = s; }
                    void setOther(String s) { other.value = s; }
                }
                """)).isEmpty();
    }

    @Test
    public void readResolveMustBeInheritedBySubclasses() {
        String code = """
                class Key<K> implements java.io.Serializable {
                    private Object readResolve() { return this; }
                }
                """;
        ReadResolveVisibilityRule rule = new ReadResolveVisibilityRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(2);
        assertThat(RuleTests.lines(rule, code.replace("private", "protected"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("class", "final class"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("private Object", "private Key() {} private Object"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("readResolve()", "readResolve(int n)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("java.io.", "custom."))).isEmpty();
        assertThat(RuleTests.lines(rule, "interface Serializable {} " + code.replace("java.io.", ""))).isEmpty();
    }

    @Test
    public void checksConcreteInitializersAndInheritedMarkers(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("Job.java"), """
                import java.io.*;
                import java.util.*;
                import java.util.concurrent.locks.*;
                class Job implements Serializable {
                    private Object parser = new StringTokenizer("x");
                    private Object serializable = new LinkedList<String>();
                    private Lock lock = new ReentrantLock();
                    private Object inherited = new Child();
                    private transient Object cache = new Object();
                    private static Object shared = new Object();
                    private Object first = new Date(), second = new Object();
                }
                class Base implements Serializable {}
                class Child extends Base {}
                """);
        assertThat(new NonSerializableFieldRule().checkProject(new FileSystemSourceLoader().load(root).sources()))
                .extracting(Violation::line).containsExactly(5, 11);
    }

    @Test
    public void inheritedLibraryContractRequiresEvidenceAboutTheInstance(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("Registry.java"), """
                import java.util.*;
                class Registry extends HashMap<String, String> {
                    private Thread worker;
                    private Map<String, Thread> workers = new HashMap<>();
                    private final Object monitor = new Object();
                    private Object safe = new ArrayList<>();
                }
                """);
        assertThat(new NonSerializableFieldRule().checkProject(new FileSystemSourceLoader().load(root).sources()))
                .extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void avoidsGuessingAboutUnresolvedDependenciesOrSerializationProxies() {
        assertThat(RuleTests.checkProject(new NonSerializableFieldRule(), Map.of("Job.java", """
                class Job implements Serializable {
                    private Provider provider = new Provider();
                }
                class Provider extends LibraryType {}
                class Proxy implements Serializable {
                    private Thread worker;
                    private Object writeReplace() { return "proxy"; }
                }
                class Custom implements Serializable {
                    private Thread worker;
                    private void writeObject(java.io.ObjectOutputStream stream) {}
                }
                """))).isEmpty();
    }

    @Test
    public void distinguishesCollectionRemovalFromThreadLocalRemoval() {
        String code = """
                class Context {
                    static final ThreadLocal<Set<String>> LOCAL = new ThreadLocal<>() {
                        protected Set<String> initialValue() { return new HashSet<>(); }
                    };
                    static Set<String> current() { return LOCAL.get(); }
                    void begin(String id) { current().add(id); }
                    void end(String id) { current().remove(id); }
                }
                """;
        ThreadLocalNotRemovedRule rule = new ThreadLocalNotRemovedRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(2);
        assertThat(RuleTests.lines(rule, code.replace("remove(id);", "remove(id); Context.LOCAL.remove();"))).isEmpty();
    }

    @Test
    public void tracesLocalAliasesAndRejectsRemovalOfShadowedField() {
        assertThat(RuleTests.lines(new ThreadLocalNotRemovedRule(), """
                class Context {
                    final ThreadLocal<Map<String,String>> cache = ThreadLocal.withInitial(HashMap::new);
                    final ThreadLocal<String> value = new ThreadLocal<>();
                    void process() {
                        Map<String,String> alias = cache.get();
                        alias.put("a", "b");
                        alias.remove("a");
                        this.value.set("value");
                    }
                    void cleanup(ThreadLocal<String> value) { value.remove(); }
                }
                """)).containsExactly(2, 3);
    }

    @Test
    public void ignoresReadOnlyCacheAndRecognizesCleanupThroughAlias() {
        assertThat(RuleTests.lines(new ThreadLocalNotRemovedRule(), """
                class Context {
                    final ThreadLocal<String> value = new ThreadLocal<>();
                    final ThreadLocal<List<String>> items = ThreadLocal.withInitial(ArrayList::new);
                    final ThreadLocal<DateFormat> dates = ThreadLocal.withInitial(SimpleDateFormat::new);
                    void process() {
                        value.set("value");
                        ThreadLocal<String> alias = value;
                        try { dates.get().format(new Date()); } finally { alias.remove(); }
                        items.get().add("a");
                        items.get().remove("a");
                        items.get().clear();
                    }
                }
                """)).isEmpty();
    }
}
