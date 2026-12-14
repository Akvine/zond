package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.UnorderedSharedAccessRule;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;
import ru.akvine.zond.rules.support.CallGraph;

import java.util.List;
import java.util.Map;

class SpringDispatchTest {
    private List<String> targets(String beans, String receiver) {
        List<SourceFile> sources = RuleTests.project(Map.of("Beans.java", """
                interface Policy { int decide(); }
                class First implements Policy { public int decide() { return 0; } }
                class Second implements Policy { public int decide() { return 1; } }
                @Configuration class Config {
                    %s
                }
                @Service class Consumer {
                    %s
                    int use() { return policy.decide(); }
                }
                """.formatted(beans, receiver)));
        CallGraph graph = CallGraph.of(sources);
        MethodCallExpr call = sources.getFirst().findAll(MethodCallExpr.class, c -> c.getNameAsString().equals("decide")).getFirst();
        return graph.targetsOf(call).stream().map(m -> (ClassOrInterfaceDeclaration) m.getParentNode().orElseThrow())
                .map(ClassOrInterfaceDeclaration::getNameAsString).toList();
    }

    @Test
    public void beanMethodsAliasesAndSetterInjection() {
        String beans = """
                @Bean(name={"fast", "primaryAlias"}) Policy first() { return new First(); }
                @Bean @Primary Policy second() { return new Second(); }
                """;
        assertThat(targets(beans, "@Autowired Policy policy;")).containsExactly("Second");
        assertThat(targets(beans, "@Resource(name=\"primaryAlias\") Policy policy;")).containsExactly("First");
        assertThat(targets(beans, """
                Policy policy;
                @Autowired void set(@Qualifier("fast") Policy p){ this.policy=p; }
                """)).containsExactly("First");
        assertThat(targets(beans, """
                Policy policy;
                Consumer(@Named("fast") Policy p){ this.policy=p; }
                """)).containsExactly("First");
        assertThat(targets(beans.replace("@Primary",""), "@Autowired Policy policy;"))
                .containsExactlyInAnyOrder("First", "Second");
        assertThat(targets(beans.replace("new First()", "lookup()"), "@Autowired Policy policy;"))
                .containsExactlyInAnyOrder("First", "Second");
    }

    @Test
    public void distinguishLocalConstructionFromInjectedProxyWithInheritedAdvice() {
        List<SourceFile> sources = RuleTests.project(Map.of("Jobs.java", """
                class Box { int n; }
                interface Job { @Async void update(Box b); }
                @Service class Worker implements Job { public void update(Box b){ b.n=1; } }
                @Service class Client {
                    @Autowired Job job;
                    void one(Box box) {
                        job.update(box);
                        use(box.n);
                    }
                    void two(Box box) {
                        Worker first=new Worker();
                        Worker alias=first;
                        alias.update(box);
                        use(box.n);
                    }
                }
                """));
        List<Violation> result = new UnorderedSharedAccessRule().check(sources.getFirst());
        assertThat(result).extracting(v -> v.line()).containsExactly(8);
    }

    @Test
    public void aliasChainDoesNotConfuseThisWithProxy() {
        String code = """
                @Service class Job {
                    @Autowired Job self;
                    @Transactional public void save() {}
                    void run() {
                        Job a=this; Job b=a;
                        b.save();
                        Job c=self;
                        c.save();
                        Job d=this; d=self;
                        d.save();
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalSelfInvocationRule(), code)).containsExactly(6);
    }
}
