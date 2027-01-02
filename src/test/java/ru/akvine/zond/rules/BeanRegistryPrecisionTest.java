package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.support.CallGraph;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class BeanRegistryPrecisionTest {
    private static final String REGISTRY = """
            import org.springframework.beans.factory.BeanFactory;
            import java.util.Map;
            interface Task { void run(int id); }
            abstract class Storage implements Task {
                ItemRepository repository;
                public void run(int id) { repository.findById(id); }
            }
            @Service class Archive extends Storage {}
            @Service class Local implements Task {
                public void run(int id) {}
            }
            class Dispatcher {
                private final BeanFactory beans;
                private static final Map<String, Class<? extends Task>> TYPES = %s;
                public Dispatcher(BeanFactory beans) { this.beans = beans; }
                public void execute(String key, int[] ids) {
                    Class<? extends Task> requested = %s;
                    if (requested == null) { return; }
                    for (int id : ids) { %s }
                }
            }
            """;
    private static final String BOTH = "Map.of(\"archive\", Archive.class, \"local\", Local.class)";
    private static final String CALL = "beans.getBean(requested).run(id);";
    private static final String ALIAS = "Task task = beans.getBean(requested); task.run(id);";

    public List<String> targets(String source) {
        List<SourceFile> project = RuleTests.project(Map.of("Dispatcher.java", source));
        MethodCallExpr call = project.getFirst().unit().findFirst(MethodCallExpr.class,
                site -> site.getNameAsString().equals("run")).orElseThrow();
        return CallGraph.of(project).targetsOf(call).stream()
                .map(target -> ((TypeDeclaration<?>) target.getParentNode().orElseThrow()).getNameAsString()).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Map.of(\"text\", Archive.class)", "Map.of(\"a\", Archive.class, \"b\", Archive.class)",
            "Map.ofEntries(Map.entry(\"k\", Archive.class))", "java.util.Collections.singletonMap(\"a\", Archive.class)"})
    public void inheritsOperationForEveryClassInTheRegistry(String initializer) {
        for (String call : List.of(CALL, ALIAS)) {
            String source = REGISTRY.formatted(initializer, "TYPES.get(key)", call);
            assertThat(targets(source)).containsExactly("Storage");
            assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), source)).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {CALL, ALIAS})
    public void constantKeyAndAliasSelectOneService(String call) {
        String local = REGISTRY.formatted(BOTH, "TYPES.get(\"local\")", call);
        String archive = REGISTRY.formatted(BOTH, "TYPES.get(\"archive\")", call);
        assertThat(targets(local)).containsExactly("Local");
        assertThat(targets(archive)).containsExactly("Storage");
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), local)).isEmpty();
        assertThat(RuleTests.lines(new RepositoryCallInLoopRule(), archive)).hasSize(1);
    }

    @Test
    public void unknownOrChangedKeyKeepsEveryImplementation() {
        String source = REGISTRY.formatted(BOTH, "TYPES.get(key)", CALL);
        assertThat(targets(source)).containsExactlyInAnyOrder("Local", "Storage");
        String single = REGISTRY.formatted("Map.of(\"text\", Local.class)", "TYPES.get(key)", CALL);
        assertThat(targets(single.replace("static final Map", "static Map")))
                .containsExactlyInAnyOrder("Local", "Storage");
        assertThat(targets(single.replace("if (requested", "if (ids.length > 10) { requested = Archive.class; } if (requested")))
                .containsExactlyInAnyOrder("Local", "Storage");
        assertThat(targets(single.replace("Map.of(\"text\", Local.class)", "new java.util.HashMap<>()")))
                .containsExactlyInAnyOrder("Local", "Storage");
    }

    @Test
    public void sameMethodNameInUnrelatedFactoryDoesNotProveARealReceiver() {
        String source = REGISTRY.formatted(BOTH, "TYPES.get(\"local\")", CALL);
        assertThat(targets(source.replace("org.springframework.beans.factory.BeanFactory", "app.BeanFactory"))).isEmpty();
        assertThat(targets(source.replace("java.util.Map", "app.Map"))).containsExactlyInAnyOrder("Local", "Storage");
        assertThat(targets(source.replace("Class<? extends Task> requested = TYPES.get(\"local\")", "Class<?> requested = unknown()"))).isEmpty();
    }

    @Test
    public void prototypeLifecycleAlsoUsesTheSelectedClassLiteral() {
        String source = REGISTRY.formatted(BOTH, "TYPES.get(\"local\")", "beans.getBean(requested);")
                .replace("@Service class Local", "@Service @Scope(\"prototype\") class Local")
                .replace("public void run(int id) {}", """
                        ItemRepository repository;
                        @PostConstruct public void init() { repository.findAll(); }
                        public void run(int id) {}
                        """);
        RepositoryCallInLoopRule rule = new RepositoryCallInLoopRule();
        assertThat(RuleTests.lines(rule, source)).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("prototype", "singleton"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("TYPES.get(\"local\")", "TYPES.get(key)"))).isEmpty();
    }
}
