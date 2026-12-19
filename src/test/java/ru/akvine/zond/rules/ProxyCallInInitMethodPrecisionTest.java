package ru.akvine.zond.rules;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ProxyCallInInitMethodRule;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

public class ProxyCallInInitMethodPrecisionTest {
    private final ProxyCallInInitMethodRule rule = new ProxyCallInInitMethodRule();

    @Test
    public void skipsMethodBodiesWhenThereIsNoProxyBehavior() {
        SourceFile source = RuleTests.parse(Path.of("Cache.java"), """
                @Service class Cache {
                    private OrderRepository orderRepository;
                }
                """);
        CountingMethod init = new CountingMethod("init", "{ orderRepository.findAll(); }");
        init.setPublic(true).addMarkerAnnotation("PostConstruct");
        source.unit().getClassByName("Cache").orElseThrow().addMember(init);

        assertThat(rule.check(source)).isEmpty();
        assertThat(init.traversals).isZero();
    }

    @Test
    public void visitsSharedHelperOnceButChecksBothInitializationPaths() {
        SourceFile source = RuleTests.parse(Path.of("Cache.java"), """
                @Transactional
                class Cache implements InitializingBean {
                    private OrderRepository orderRepository;
                    private Cache self;
                    @PostConstruct public void start() { warmUp(); }
                    public void afterPropertiesSet() { this.warmUp(); }
                    @Async public void refresh() {}
                }
                """);
        CountingMethod helper = new CountingMethod("warmUp", "{ orderRepository.findAll(); self.refresh(); }");
        helper.setPrivate(true);
        source.unit().getClassByName("Cache").orElseThrow().addMember(helper);

        List<Violation> findings = rule.check(source);

        assertThat(helper.traversals).isOne();
        assertThat(findings).satisfiesExactly(
                issue -> assertThat(issue.message()).contains("@Transactional на классе", "'start'"),
                issue -> assertThat(issue.message()).contains("@Transactional на классе", "'afterPropertiesSet'"),
                issue -> assertThat(issue.message()).contains("@Async", "'start' -> 'warmUp'"));
    }

    @Test
    public void honorsRemainingDepthForSharedHelpersAndStopsAtCycles() {
        List<Violation> findings = RuleTests.check(rule, """
                @Transactional
                class Loader implements InitializingBean {
                    private OrderRepository orderRepository;
                    @PostConstruct public void start() { relay(); }
                    public void afterPropertiesSet() { shared(); }
                    private void relay() { shared(); }
                    private void shared() { read(); }
                    private void read() { orderRepository.findAll(); }
                }
                @Transactional
                class Cycle {
                    @PostConstruct public void start() { run(); }
                    private void run() { start(); }
                }
                """);
        assertThat(findings).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("@Transactional на классе 'Loader'", "'afterPropertiesSet'"));
    }

    @Test
    public void ignoresNestedMethodBodiesAndDoesNotDuplicateDirectAnnotation() {
        List<Violation> findings = RuleTests.check(rule, """
                @Transactional
                class Loader implements InitializingBean {
                    private OrderRepository orderRepository;
                    private Loader self;
                    @Async @PostConstruct public void start() { orderRepository.findAll(); }
                    public void afterPropertiesSet() {
                        class Deferred {
                            public void later() { orderRepository.findAll(); self.start(); }
                        }
                    }
                }
                """);
        assertThat(findings).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("@Async на методе инициализации 'start'"));
    }

    @Test
    public void keepsSelfInvocationChecksWithoutClassTransactionAndSelectsOverloads() {
        assertThat(RuleTests.lines(rule, """
                class Mailer {
                    private Mailer self;
                    @PostConstruct public void start() {
                        self.send(1);
                        self.send("ready");
                    }
                    public void send(int code) {}
                    @Async public void send(String value) {}
                }
                """)).containsExactly(5);
    }

    public static final class CountingMethod extends MethodDeclaration {
        private int traversals;

        public CountingMethod(String name, String body) {
            setName(name);
            setType("void");
            setBody(StaticJavaParser.parseBlock(body));
        }

        @Override
        public <T extends Node> List<T> findAll(Class<T> type) {
            return findAll(type, ignored -> true);
        }

        @Override
        public <T extends Node> List<T> findAll(Class<T> type, Predicate<T> filter) {
            if (type == MethodCallExpr.class) {
                traversals++;
            }
            return super.findAll(type, filter);
        }
    }
}
