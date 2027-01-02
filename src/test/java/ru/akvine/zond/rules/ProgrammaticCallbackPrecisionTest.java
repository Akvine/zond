package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ApplicationEntrypoints;
import ru.akvine.zond.rules.support.ProjectUsages;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ProgrammaticCallbackPrecisionTest {
    private static final String APP = """
            package sample;
            import org.springframework.beans.factory.support.*;
            import org.springframework.scheduling.support.MethodInvokingRunnable;
            class Worker {
                public void tick() {}
                public void tick(int attempt) {}
            }
            class Other {
                public void tick() {}
            }
            class Launch {
                public static void main(String[] args) {
                    new Other();
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "BeanDefinitionBuilder.genericBeanDefinition(Worker.class).setInitMethodName(\"tick\");",
            "BeanDefinitionBuilder.rootBeanDefinition(Worker.class).setLazyInit(true).setDestroyMethodName(\"tick\");",
            "RootBeanDefinition def = new RootBeanDefinition(Worker.class); def.setInitMethodName(\"tick\");",
            "GenericBeanDefinition def = new GenericBeanDefinition(); def.setBeanClass(Worker.class); def.setInitMethodName(\"tick\");",
            "MethodInvokingRunnable job = new MethodInvokingRunnable(); job.setTargetObject(new Worker()); job.setTargetMethod(\"ti\" + \"ck\");"
    })
    public void protectsOnlyTheRegisteredOverloadAndOwner(String registration) {
        List<SourceFile> files = RuleTests.project(Map.of("Launch.java", APP.formatted(registration)));
        ProjectUsages uses = ProjectUsages.of(files);
        List<MethodDeclaration> candidates = files.getFirst().nodesOf(MethodDeclaration.class).stream()
                .filter(method -> method.getNameAsString().equals("tick")).toList();
        assertThat(candidates).extracting(uses::isMethodDead).containsExactly(false, true, true);
    }

    @Test
    public void initializationOnAnInterfaceFactoryBelongsToTheCreatedType() {
        String code = """
                package sample;
                interface Task {}
                class Worker implements Task {
                    public void begin() {}
                    public void begin(long period) {}
                }
                class Unrelated implements Task { public void begin() {} }
                @Configuration class Tasks {
                    @Bean(initMethod="begin") public Task task() {
                        return new Worker();
                    }
                }
                """;
        List<SourceFile> files = RuleTests.project(Map.of("Tasks.java", code));
        ApplicationEntrypoints.install(files);
        assertThat(files.getFirst().nodesOf(MethodDeclaration.class).stream()
                .filter(method -> method.getNameAsString().equals("begin")))
                .extracting(ApplicationEntrypoints::registered).containsExactly(true, false, false);
    }

    @Test
    public void preservesAContainerCallbackBehindTwoMetaAnnotations() {
        String code = """
                @Scheduled(fixedDelay = 1000) @interface Periodic {}
                @Periodic @interface EverySecond {}
                class Worker {
                    @EverySecond public void tick() {}
                    public void tick(int ignored) {}
                }
                """;
        List<SourceFile> files = RuleTests.project(Map.of("Worker.java", code));
        ApplicationEntrypoints.install(files);
        assertThat(files.getFirst().nodesOf(MethodDeclaration.class))
                .extracting(ApplicationEntrypoints::registered).containsExactly(true, false);
    }
}
