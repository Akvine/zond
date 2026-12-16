package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.rules.codesmell.ArrayDeclaratorBracketsRule;
import ru.akvine.zond.rules.codesmell.LargeAnonymousClassRule;
import ru.akvine.zond.rules.codesmell.ModifierOrderRule;
import ru.akvine.zond.rules.codesmell.RawTypeRule;
import ru.akvine.zond.rules.codesmell.RedundantConstructorTypeArgumentsRule;
import ru.akvine.zond.rules.codesmell.RedundantMemberModifierRule;
import ru.akvine.zond.rules.codesmell.UnusedTypeParameterRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StyleRulesAccuracyTest {
    @Test
    public void countsAnonymousImplementationAndAcceptsNamedExtraction() {
        LargeAnonymousClassRule rule = new LargeAnonymousClassRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-692.max-lines", "4")));
        String source = """
                interface State {
                    State INITIAL = new State() {
                        private int value;
                        public void increment() { value++; }
                        public int value() { return value; }
                    };
                    void increment();
                    int value();
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2);
        String extracted = source.replace("State INITIAL = new State()", "class Initial implements State");
        assertThat(RuleTests.lines(rule, extracted)).isEmpty();
    }

    @Test
    public void ignoresMultilineConstructorArgumentsAndBodiesAtLimit() {
        LargeAnonymousClassRule rule = new LargeAnonymousClassRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-692.max-lines", "3")));
        assertThat(RuleTests.lines(rule, """
                class Factory {
                    Object handler = new Handler(
                        first,
                        second,
                        third) {
                        public void invoke() {}
                    };
                }
                """)).isEmpty();
    }

    @Test
    public void excludesWhitespaceBeforeAnonymousBodyWithOrWithoutArguments() {
        LargeAnonymousClassRule rule = new LargeAnonymousClassRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-692.max-lines", "2")));
        String source = """
                class Factory {
                    Object first = new Object(


                    ) { int value; };
                    Object second = new Handler(id,

                            value

                    ) { int value; };
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
    }

    @Test
    public void tracksTypeParameterReferencesIncludingNestedGenericsAndBounds() {
        UnusedTypeParameterRule rule = new UnusedTypeParameterRule();
        String source = """
                interface Listener<T> extends Events {
                    Events onError(Exception cause);
                }
                class Cache<T extends Comparable<T>, K> {
                    java.util.Map<K, java.util.List<T[]>> elements;
                    public <R> R load() { return null; }
                    public <U> void reset() { }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(1, 7);
        String fixed = source.replace("Listener<T>", "Listener").replace("<U> void", "void");
        assertThat(RuleTests.lines(rule, fixed)).isEmpty();
    }

    @Test
    public void separatesGenericScopesAndIgnoresEmptyMarkerTypes() {
        assertThat(RuleTests.lines(new UnusedTypeParameterRule(), """
                class Tag<T> {}
                interface Parent<T> {}
                interface Child<T> extends Parent<T> { void reset(); }
                class Storage<T> {
                    public <T> T get(T key) { return key; }
                }
                class Adapter {
                    @Override public <V> void invoke() {}
                }
                """)).containsExactly(4);
    }

    @Test
    public void diamondRequiresEquivalentTargetTypeAndVerifiedCollectionConstructor() {
        RedundantConstructorTypeArgumentsRule rule = new RedundantConstructorTypeArgumentsRule();
        String code = """
                import java.util.*;
                class Cache<T> {
                    private List<Edge<T>> edges = new ArrayList<Edge<T>>();
                    private Map<String,T> data = new HashMap<String,T>();
                    private List<T> compact = new ArrayList<>();
                    private List<? extends Number> defaults = new ArrayList<Integer>();
                    private List<T> derived = new ArrayList<T>() {};
                    private List<T> copy = new ArrayList<T>(compact);
                    private Object any = new ArrayList<String>();
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(3, 4);
        String shorter = code.replace("new ArrayList<Edge<T>>()", "new ArrayList<>()")
                .replace("new HashMap<String,T>()", "new HashMap<>()");
        assertThat(RuleTests.lines(rule, shorter)).isEmpty();
        assertThat(RuleTests.lines(rule, """
                import java.util.List;
                import local.ArrayList;
                class Store { List<Long> ids = new ArrayList<Long>(); }
                """)).isEmpty();
    }

    @Test
    public void rawReflectionTokensAcceptWildcardAndIgnoreClassLiterals() {
        RawTypeRule rule = new RawTypeRule();
        String source = """
                import java.lang.reflect.Method;
                interface Invoker {
                    Class type();
                    java.lang.Class other();
                    Class<?> generic();
                    default Class<?> token() { return Method.class; }
                    default boolean verify(Object value) { return value instanceof Class; }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3, 4);
        assertThat(RuleTests.lines(rule, source.replace("Class type", "Class<?> type")
                .replace("Class other", "Class<?> other"))).isEmpty();
    }

    @Test
    public void rawReflectionTokensRespectLocalTypesAndOverriddenSignatures() {
        RawTypeRule rule = new RawTypeRule();
        assertThat(RuleTests.lines(rule, """
                import application.Class;
                interface Model { Class body(); }
                """)).isEmpty();
        assertThat(RuleTests.lines(rule, """
                class Class {}
                class Local { public Class body() { return null; } }
                """)).isEmpty();
        assertThat(RuleTests.lines(rule, """
                interface Factory<Class> { Class get(); }
                class External {
                    @Override public Class get(Class input) { return input; }
                }
                """)).isEmpty();
    }

    @Test
    public void detectsOnlyExplicitPublicOnInterfaceMethods() {
        RedundantMemberModifierRule rule = new RedundantMemberModifierRule();
        String source = """
                interface Contract {
                    public void save();
                    void other();
                    private void helper() {}
                    default void dispatch() { helper(); }
                }
                class Client { public void save() {} }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("public void save();", "void save();"))).isEmpty();
    }

    @Test
    public void recognizesMisplacedVisibilityWithoutReorderingUnrelatedModifiers() {
        ModifierOrderRule rule = new ModifierOrderRule();
        String source = """
                class Loader {
                    static private interface Handler {}
                    final protected int state = 0;
                    static public void clear() {}
                    private static final String NAME = "main";
                    static final String ID = "id";
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 3, 4);
        assertThat(RuleTests.lines(rule, source.replace("static private", "private static")
                .replace("final protected", "protected final").replace("static public", "public static"))).isEmpty();
    }

    @Test
    public void reportsEachArrayDeclarationOnceAndPreservesMixedDeclarations() {
        ArrayDeclaratorBracketsRule rule = new ArrayDeclaratorBracketsRule();
        String source = """
                class Payload {
                    int matrix[][];
                    int one, two[];
                    String[] keys;
                    int[] nested[];
                    String annotated @Tag [];
                    public int size(String parts[]) {
                        String names[] = parse();
                        return names.length;
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 5, 7, 8);
        String changed = source.replace("int matrix[][]", "int[][] matrix")
                .replace("int[] nested[]", "int[][] nested")
                .replace("String parts[]", "String[] parts")
                .replace("String names[]", "String[] names");
        assertThat(RuleTests.lines(rule, changed)).isEmpty();
    }
}
