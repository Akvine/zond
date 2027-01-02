package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import org.springframework.stereotype.Component;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.SpringEnvironments;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class ProfileSpecificBeanMissingRule extends EnterpriseRule {

    public ProfileSpecificBeanMissingRule() {
        super(RuleCodes.PROFILE_SPECIFIC_BEAN_MISSING_RULE_CODE,
                "В явно активном профиле нет подходящего бина для обязательной зависимости",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        List<ClassOrInterfaceDeclaration> beans = scan.classes().all().stream().filter(SpringBeans::isBean).toList();
        for (SpringEnvironments.Model model : SpringEnvironments.models(scan.context())) {
            inspect(scan, beans, model);
        }
    }

    public void inspect(Review scan, List<ClassOrInterfaceDeclaration> beans, SpringEnvironments.Model model) {
        SpringConditions conditions = model.conditions();
        Set<String> available = new HashSet<>();
        Set<String> excluded = new HashSet<>();
        for (ClassOrInterfaceDeclaration bean : beans) {
            Set<String> types = conditions.match(bean) == SpringConditions.Match.NO ? excluded : available;
            types.add(bean.getNameAsString());
            bean.getImplementedTypes().forEach(i -> types.add(i.getNameAsString()));
            bean.getExtendedTypes().forEach(i -> types.add(i.getNameAsString()));
            ProjectDeclarations.of(bean).ancestors(bean).forEach(parent -> types.add(parent.getNameAsString()));
        }
        scan.methods().filter(m -> Annotations.has(m, "Bean")).forEach(m -> {
            boolean off = conditions.match(m) == SpringConditions.Match.NO || m.findAncestor(ClassOrInterfaceDeclaration.class)
                    .filter(c -> conditions.match(c) == SpringConditions.Match.NO).isPresent();
            Set<String> types = off ? excluded : available;
            types.add(m.getTypeAsString());
            if (m.getType().isClassOrInterfaceType()) {
                types.add(m.getType().asClassOrInterfaceType().getNameAsString());
                scan.classes().resolve(m.getType().asClassOrInterfaceType()).ifPresent(implementation -> {
                    implementation.getImplementedTypes().forEach(parent -> types.add(parent.getNameAsString()));
                    ProjectDeclarations.of(m).ancestors(implementation)
                            .forEach(parent -> types.add(parent.getNameAsString()));
                });
            }
        });
        excluded.removeAll(available);
        if (excluded.isEmpty()) {
            return;
        }
        for (ClassOrInterfaceDeclaration bean : beans) {
            if (conditions.match(bean) != SpringConditions.Match.YES) {
                continue;
            }
            for (SpringBeans.Dependency d : SpringBeans.findDependencies(bean)) {
                if (d.deferred()
                        || d.declaredType()
                                .findAncestor(FieldDeclaration.class)
                                .filter(
                                        f ->
                                                "false"
                                                                .equals(
                                                                        Evidence.annotation(
                                                                                f,
                                                                                "Autowired",
                                                                                "required"))
                                                        || Annotations.has(f, "Nullable"))
                                .isPresent()
                        || d.declaredType()
                                .findAncestor(Parameter.class)
                                .filter(p -> Annotations.has(p, "Nullable"))
                                .isPresent()) {
                    continue;
                }
                if (!excluded.contains(d.type())) {
                    continue;
                }
                String profile = model.label().isEmpty() ? "" : " для профилей " + model.label();
                scan.report(d.declaredType(), "Условия конфигурации исключают найденные реализации "
                        + d.type() + profile);
            }
        }
    }
}
