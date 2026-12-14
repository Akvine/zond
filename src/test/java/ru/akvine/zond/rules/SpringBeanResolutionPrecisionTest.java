package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.SpringConditions;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringBeanResolutionPrecisionTest {
    public List<String> targets(String first, String second, String injection, String profile) {
        List<SourceFile> sources = RuleTests.project(Map.of("Beans.java", """
                @Qualifier @interface Region { String value(); }
                @Profile("prod") @interface Production {}
                interface Policy { int decide(); }
                @Service %s class First implements Policy { public int decide() { return 0; } }
                @Service %s class Second implements Policy { public int decide() { return 1; } }
                @Service class Consumer {
                    private final Policy policy;
                    Consumer(%s Policy value) { this.policy = value; }
                    int run() { return 1 / policy.decide(); }
                }
                """.formatted(first, second, injection)));
        ConfigFile config = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("spring.profiles.active", profile, 1)));
        SpringConditions.install(List.of(new ScanContext(Path.of("."), sources, List.of(config), List.of())));
        CallGraph graph = CallGraph.of(sources);
        MethodCallExpr call = sources.getFirst().findAll(MethodCallExpr.class,
                c -> c.getNameAsString().equals("decide")).getFirst();
        return graph.targetsOf(call).stream()
                .map(target -> (ClassOrInterfaceDeclaration) target.getParentNode().orElseThrow())
                .map(ClassOrInterfaceDeclaration::getNameAsString).toList();
    }

    @Test
    public void qualifierIsAppliedBeforePrimary() {
        assertThat(targets("@Region(\"east\")", "@Primary @Region(\"west\")", "@Region(\"east\")", "prod"))
                .containsExactly("First");
        assertThat(targets("@Region(\"east\")", "@Primary @Region(\"west\")", "", "prod")).containsExactly("Second");
    }

    @Test
    public void composedProfileCanDisablePrimary() {
        assertThat(targets("@Production @Primary", "", "", "prod")).containsExactly("First");
        assertThat(targets("@Production @Primary", "", "", "dev")).containsExactly("Second");
        assertThat(targets("@Fallback", "", "", "prod")).containsExactly("Second");
    }

    @Test
    public void uncertainConditionsOnlyPreventSelectionWhenTheyCouldChangeTheWinner() {
        assertThat(targets("@Primary", "@Conditional(Some.class)", "", "prod")).containsExactly("First");
        assertThat(targets("@Conditional(Some.class) @Primary", "", "", "prod"))
                .containsExactlyInAnyOrder("First", "Second");
        assertThat(targets("@Primary", "@Primary", "", "prod")).containsExactlyInAnyOrder("First", "Second");
    }
}
