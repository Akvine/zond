package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.BeanDependencyIndex;
import ru.akvine.zond.rules.support.OrderedCycles;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

@Component
public class CircularDependencyRule extends AbstractRule implements ProjectRule, ContextRule {
    private static final String ARROW = " -> ";
    // Циклы разрешены настройкой: приложение стартует, о самой настройке говорит jr:395
    private static final String ALLOW_CIRCULAR_REFERENCES = "spring.main.allow-circular-references";
    private static final String TRUE = "true";

    /**
     * Бин и файл, в котором он объявлен
     */
    private record Bean(ClassOrInterfaceDeclaration type, SourceFile sourceFile) {
    }

    private static final String KEY_SEPARATOR = "\u0000";

    @Override
    public String code() {
        return RuleCodes.CIRCULAR_DEPENDENCY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет циклические зависимости между Spring-бинами";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkProject(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        SpringConditions conditions = SpringConditions.of(context);
        boolean allowed = conditions.explicitProfiles()
                ? conditions.setting(ALLOW_CIRCULAR_REFERENCES).filter(TRUE::equalsIgnoreCase).isPresent()
                : context.configFiles().stream()
                .filter(file -> !file.isNonProduction())
                .flatMap(file -> file.find(ALLOW_CIRCULAR_REFERENCES).stream())
                .anyMatch(property -> TRUE.equalsIgnoreCase(property.value().replace("\"", "").trim()));
        return find(context.sources(), allowed, conditions);
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        return find(sourceFiles, false, null);
    }

    public List<Violation> find(List<SourceFile> sourceFiles, boolean allowed, SpringConditions conditions) {
        // Сортировка по имени делает обход и отчет предсказуемыми. Два класса OrderService из разных пакетов -
        // два разных бина, поэтому к имени в ключе добавлено полное имя класса
        Map<String, Bean> beans = new TreeMap<>();
        for (SourceFile sourceFile : sourceFiles) {
            for (ClassOrInterfaceDeclaration type : sourceFile.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!SpringBeans.isBean(type) || conditions != null && conditions.match(type) == SpringConditions.Match.NO) {
                    continue;
                }
                String key = keyOf(type);
                beans.put(key, new Bean(type, sourceFile));
            }
        }

        BeanDependencyIndex index = new BeanDependencyIndex();
        beans.forEach((key, bean) -> index.add(key, bean.type()));
        Map<String, Set<String>> dependencies = new HashMap<>();
        beans.forEach((key, bean) -> dependencies.put(key, index.requiredBy(bean.type())));
        OrderedCycles cycles = new OrderedCycles(dependencies);

        List<Violation> violations = new ArrayList<>();
        for (Map.Entry<String, Bean> entry : beans.entrySet()) {
            String start = entry.getKey();
            List<String> cycle = cycles.firstFrom(start);
            if (cycle.isEmpty()) {
                continue;
            }

            Bean bean = entry.getValue();
            String path = cycle.stream().map(key -> beans.get(key).type().getNameAsString())
                    .collect(Collectors.joining(ARROW)) + ARROW + bean.type().getNameAsString();
            violations.add(allowed
                    ? violation(bean.sourceFile(), bean.type(), "Циклическая зависимость бинов: " + path
                            + ": приложение стартует только благодаря " + ALLOW_CIRCULAR_REFERENCES + "=true, а бин"
                            + " из цикла получает зависимость, которая еще не готова; разорвите цикл, вынеся общую"
                            + " логику в отдельный бин").withLevel(ErrorLevel.MINOR)
                    : violation(bean.sourceFile(), bean.type(), "Циклическая зависимость бинов: " + path
                            + ": Spring не сможет создать их в правильном порядке, с версии Boot 2.6 приложение"
                            + " не стартует; разорвите цикл, вынеся общую логику в отдельный бин"));
        }
        return violations;
    }

    // Простое имя идет первым: порядок обхода и бин, к которому привязана находка, зависят от него, как и раньше
    private String keyOf(ClassOrInterfaceDeclaration type) {
        return type.getNameAsString() + KEY_SEPARATOR + type.getFullyQualifiedName().orElse("");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}
