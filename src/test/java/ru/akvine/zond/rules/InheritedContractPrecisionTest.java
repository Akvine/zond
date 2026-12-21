package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class InheritedContractPrecisionTest {
    @Test
    public void inheritsCallbacksThroughTwoLevelsAndFollowsTheirCalls() {
        List<Violation> findings = scan("""
                import java.util.*;
                abstract class CursorBase {
                    public boolean hasNext() { return available(); }
                    public boolean hasMoreElements() { return hasNext(); }
                    public boolean hasNext(int n) { return false; }
                    public boolean available() { return true; }
                    public void obsolete() {}
                }
                abstract class Cursor extends CursorBase {}
                class Keys extends Cursor implements Iterator<String>, Enumeration<String> {
                    public String next() { return ""; }
                    public String nextElement() { return ""; }
                }
                class App { public static void main(String[] args) { new Keys(); } }
                """);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(5, 7);
    }

    @Test
    public void anOverrideHidesTheBaseImplementationAndADeadChildDoesNotActivateAnInterface() {
        List<Violation> findings = scan("""
                class Parent {
                    public void run() {}
                    public String call() { return ""; }
                }
                class Task extends Parent implements Runnable {
                    @Override public void run() {}
                }
                class Unused extends Parent implements java.util.concurrent.Callable<String> {}
                class App { public static void main(String[] args) { new Task(); } }
                """);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(2, 3);
    }

    @Test
    public void substitutesGenericArgumentsOfTheInterfaceAndBaseClassBeforeSelectingOverloads() {
        List<Violation> findings = scan("""
                interface Sink<T> { void accept(T element); }
                interface Writer<V> extends Sink<V> {}
                class Parent<B> {
                    public void accept(B item) { internal(); }
                    public void accept(Integer other) {}
                    public void internal() {}
                }
                class Handler extends Parent<String> implements Writer<String> {}
                class App { public static void main(String[] args) { new Handler(); } }
                """);
        assertThat(findings).extracting(Violation::line).contains(5).doesNotContain(4, 6);
    }

    @Test
    public void aProjectTypeNamedIteratorTakesPrecedenceAndStaticMethodsAreNotCallbacks() {
        List<Violation> findings = scan("""
                interface Iterator {
                    void advance();
                    static void prepare() {}
                }
                class Parent {
                    public boolean hasNext() { return true; }
                    public void advance() {}
                    public static void prepare() {}
                }
                class Cursor extends Parent implements Iterator {}
                class App { public static void main(String[] args) { new Cursor(); } }
                """);
        assertThat(findings).extracting(Violation::line).contains(6, 8).doesNotContain(7);
    }

    private List<Violation> scan(String source) {
        int entryPoint = source.indexOf("class App");
        return RuleTests.checkProject(new UnusedMethodRule(), Map.of(
                "app/src/main/java/App.java", source.substring(entryPoint),
                "app/src/main/java/Contracts.java", source.substring(0, entryPoint)));
    }
}
