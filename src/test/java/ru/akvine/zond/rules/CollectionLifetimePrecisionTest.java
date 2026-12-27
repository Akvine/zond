package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.resources.GrowingSharedCollectionRule;
import ru.akvine.zond.rules.resources.UnboundedMapCacheRule;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionLifetimePrecisionTest {
    @Test
    public void filteringDeadReferencesDoesNotRemoveThemFromTheBackingContainer() {
        List<WeakReference<Object>> references = new ArrayList<>();
        for (int index = 0; index < 128; index++) {
            WeakReference<Object> reference = new WeakReference<>(new Object());
            references.add(reference);
            reference.clear();
        }
        assertThat(references.stream().map(WeakReference::get).filter(Objects::nonNull)).isEmpty();
        assertThat(references).hasSize(128);
        references.removeIf(item -> item.get() == null);
        assertThat(references).isEmpty();

        String code = """
                import java.lang.ref.WeakReference;
                import java.util.*;
                @Service class Sessions {
                    private final List<WeakReference<Object>> open = new ArrayList<>();
                    @EventListener
                    public void registerSession(AppInitializedEvent event) {
                        open.add(new WeakReference<>(current()));
                    }
                    public List<Object> live() {
                        return open.stream().map(WeakReference::get).filter(Objects::nonNull).toList();
                    }
                }
                """;
        GrowingSharedCollectionRule rule = new GrowingSharedCollectionRule();
        assertThat(RuleTests.check(rule, code)).hasSize(1).first().satisfies(issue ->
                assertThat(issue.message()).contains("обёртка", "removeIf", "ReferenceQueue"));
        assertThat(RuleTests.check(rule, code.replace("open.add(", "open.removeIf(ref -> ref.get() == null); open.add(")))
                .isEmpty();
    }

    private int additions(Path root, String more, String guard, String predicate) {
        return new ProjectFixture(root)
                .source("session/History.java", """
                        package session;
                        public interface History {
                            public void append(String next);
                            public boolean ready();
                        }
                        """)
                .source("session/Active.java", """
                        package session;
                        import java.util.List;
                        import java.util.concurrent.CopyOnWriteArrayList;
                        @Service public class Active implements History {
                            private final List<String> events = new CopyOnWriteArrayList<>();
                            private boolean initialized;
                            @Override public void append(String next) { events.add(next); }
                            @Override public boolean ready() { return %s; }
                        }
                        """.formatted(predicate))
                .source("session/Dispatcher.java", """
                        package session;
                        @Service public class Dispatcher {
                            private final History active;
                            private final History backup;
                            public Dispatcher(History active, History backup) {
                                this.active = active;
                                this.backup = backup;
                            }
                            public void onMessage(String data) {
                                if (%s) { active.append(data); }
                            }
                            %s
                        }
                        """.formatted(guard, more))
                .lines(new GrowingSharedCollectionRule()).size();
    }

    @Test
    public void requiresEveryCallerToCheckTheSameInstanceAndTheSameField(@TempDir Path directory) {
        String predicate = "!events.isEmpty()";
        assertThat(additions(directory.resolve("one"), "", "!active.ready()", predicate)).isZero();
        assertThat(additions(directory.resolve("other"), "", "!backup.ready()", predicate)).isOne();
        assertThat(additions(directory.resolve("inverted"), "", "active.ready()", predicate)).isOne();
        assertThat(additions(directory.resolve("flag"), "", "!active.ready()", "initialized")).isOne();
        assertThat(additions(directory.resolve("extra"), "public void again() { active.append(\"x\"); }",
                "!active.ready()", predicate)).isOne();
    }

    private static final String STORE = """
            import java.util.*;
            @Service class Lookup {
                private final Map<String, List<String>> logs = Collections.synchronizedMap(new HashMap<>());
                public void loadById(String key) {
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"logs.get(key).clear();", "logs.get(key).remove(0);",
            "Map<String,List<String>> other = new HashMap<>(); other.clear();"})
    public void clearingValuesOrAnotherMapDoesNotEvictKeys(String cleanup) {
        String statement = "logs.computeIfAbsent(key, id -> new ArrayList<>()); " + cleanup;
        assertThat(RuleTests.lines(new UnboundedMapCacheRule(), STORE.formatted(statement))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"logs.keySet().clear();", "logs.values().removeIf(List::isEmpty);",
            "Map<String,List<String>> alias = logs; alias.clear();"})
    public void removalThroughAViewOrAnAliasEvictsKeys(String cleanup) {
        String statement = "logs.computeIfAbsent(key, id -> new ArrayList<>()); " + cleanup;
        assertThat(RuleTests.lines(new UnboundedMapCacheRule(), STORE.formatted(statement))).isEmpty();
    }

    @Test
    public void tracksUpperBoundsAndDistinguishesUserTypesFromEnums() {
        UnboundedMapCacheRule rule = new UnboundedMapCacheRule();
        String put = "logs.put(key, List.of(key));";
        assertThat(RuleTests.lines(rule, STORE.formatted("if (logs.size() >= 40) { return; } " + put))).isEmpty();
        assertThat(RuleTests.lines(rule, STORE.formatted("if (logs.size() >= 0) { " + put + " }"))).hasSize(1);
        String names = STORE.formatted("logs.put(key, List.of());").replace("String key", "ClientType key")
                .replace("Map<String,", "Map<ClientType,");
        assertThat(RuleTests.lines(rule, names + "record ClientType(String id) { }")).hasSize(1);
        assertThat(RuleTests.lines(rule, names + "enum ClientType { GOLD, SILVER }")).isEmpty();
    }

    @Test
    public void metadataCacheIsBoundedByAdvisedMethodsOnlyWhenEverySourceIsKnown() {
        String aspect = """
                import java.lang.reflect.Method;
                import java.util.*;
                import org.aspectj.lang.JoinPoint;
                import org.aspectj.lang.annotation.*;
                import org.aspectj.lang.reflect.MethodSignature;
                @Aspect class Recorder {
                    private static final Map<Method, Integer> INDEX = new HashMap<>();
                    @Before("execution(* domain..*(..))")
                    public void before(JoinPoint event) {
                        MethodSignature signature = (MethodSignature) event.getSignature();
                        Method api = signature.getMethod();
                        index(api);
                    }
                    private int index(Method method) {
                        return INDEX.computeIfAbsent(method, Method::getParameterCount);
                    }
                    %s
                }
                """;
        UnboundedMapCacheRule rule = new UnboundedMapCacheRule();
        assertThat(RuleTests.lines(rule, aspect.formatted(""))).isEmpty();
        assertThat(RuleTests.lines(rule, aspect.formatted("public void visit(Method arbitrary) { index(arbitrary); }")))
                .hasSize(1);
        assertThat(RuleTests.lines(rule, aspect.formatted("").replace("org.aspectj.lang.JoinPoint", "local.JoinPoint")))
                .hasSize(1);
    }
}
