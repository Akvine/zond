package ru.akvine.zond.rules;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

/** Учитываем и конкретные реализации без @Component, чтобы обнаруживать ошибки регистрации. */
public final class TestRuleCatalog {
    private TestRuleCatalog() {
    }

    public static List<Rule> load() throws ReflectiveOperationException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(Rule.class));
        List<Rule> rules = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(Rule.class.getPackageName())) {
            Class<?> type = Class.forName(definition.getBeanClassName());
            rules.add(type.asSubclass(Rule.class).getDeclaredConstructor().newInstance());
        }
        rules.sort(Comparator.comparing(Rule::name));
        return List.copyOf(rules);
    }
}
