package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringBeans;

import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ProfileSpecificBeanMissingRule extends EnterpriseRule {
    private static final Pattern PROFILE = Pattern.compile("!?[a-zA-Z0-9_-]+");

    public ProfileSpecificBeanMissingRule() {
        super(RuleCodes.PROFILE_SPECIFIC_BEAN_MISSING_RULE_CODE,
                "В явно активном профиле нет подходящего бина для обязательной зависимости",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        String active = scan.setting("spring.profiles.active").orElse("");
        if (!active.matches("[a-zA-Z0-9_-]+") || scan.setting("spring.profiles.include").isPresent()) return;
        List<ClassOrInterfaceDeclaration> beans = scan.classes().all().stream().filter(SpringBeans::isBean).toList();
        Set<String> available = new HashSet<>();
        Set<String> excluded = new HashSet<>();
        for (ClassOrInterfaceDeclaration bean : beans) {
            Set<String> types = enabled(bean, active) ? available : excluded;
            types.add(bean.getNameAsString());
            bean.getImplementedTypes().forEach(i -> types.add(i.getNameAsString()));
            bean.getExtendedTypes().forEach(i -> types.add(i.getNameAsString()));
        }
        scan.methods().filter(m -> Annotations.has(m, "Bean")).forEach(m -> available.add(m.getTypeAsString()));
        excluded.removeAll(available);
        if (excluded.isEmpty()) return;
        for (ClassOrInterfaceDeclaration bean : beans) {
            if (!enabled(bean, active)) continue;
            for (SpringBeans.Dependency d : SpringBeans.findDependencies(bean)) {
                if (d.deferred() || d.declaredType().findAncestor(FieldDeclaration.class)
                        .filter(f -> "false".equals(annotation(f, "Autowired", "required")) || Annotations.has(f, "Nullable")).isPresent()
                        || d.declaredType().findAncestor(Parameter.class).filter(p -> Annotations.has(p, "Nullable")).isPresent()) continue;
                if (!excluded.contains(d.type())) continue;
                scan.report(d.declaredType(), "Профиль " + active + " исключает найденные реализации " + d.type());
            }
        }
    }

    private boolean enabled(ClassOrInterfaceDeclaration bean, String active) {
        String profile = annotation(bean, "Profile", "value");
        if (!PROFILE.matcher(profile).matches()) return true;
        return profile.startsWith("!") ? !profile.substring(1).equals(active) : active.equals(profile);
    }
}
