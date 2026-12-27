package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.ImportDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.ArrayList;
import java.util.List;

@Component
public class OpenInViewRule extends AbstractContextRule {
    private static final String OPEN_IN_VIEW = "spring.jpa.open-in-view";
    private static final String ENABLED = "true";

    // Признак того, что приложение вообще работает с БД через JPA, когда кода в проверке нет
    private static final List<String> JPA_PREFIXES = List.of("spring.jpa.", "spring.datasource.");
    // Код работает с JPA: без нее Open Session In View не включается, сколько бы ни было spring.datasource.*
    private static final List<String> JPA_PACKAGES = List.of(
            "jakarta.persistence", "javax.persistence", "org.springframework.data.jpa", "org.hibernate");

    @Override
    public String code() {
        return RuleCodes.OPEN_IN_VIEW_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует файлы настроек и ищет включенный Open Session In View (spring.jpa.open-in-view)";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        // Приложение на JdbcTemplate тоже задает spring.datasource.*, но сессии Hibernate у него нет
        boolean jpaInCode = context.sources().isEmpty() || context.sources().stream().anyMatch(this::usesJpa);
        List<Violation> violations = new ArrayList<>();
        boolean noServlet = SpringConditions.of(context).setting("spring.main.web-application-type")
                .filter(type -> type.equalsIgnoreCase("none") || type.equalsIgnoreCase("reactive")).isPresent();
        if (jpaInCode && !noServlet) {
            boolean hasBase = packagedConfiguration(context);
            context.configFiles().forEach(file -> violations.addAll(checkConfig(file, context, hasBase)));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private List<Violation> checkConfig(ConfigFile file, ScanContext context, boolean hasBase) {
        if (file.isNonProduction()) {
            return List.of();
        }
        String advice = "При стандартной настройке веб-приложения с JPA ленивые связи могут загружаться"
                + " при формировании ответа. Проверьте число запросов и возможность отключить Open-in-View.";
        List<ConfigProperty> settings = file.productionValues(OPEN_IN_VIEW);
        if (!settings.isEmpty()) {
            return settings.stream().filter(property -> ENABLED.equalsIgnoreCase(property.value()))
                    .map(property -> violation(file.path(), property.line(), OPEN_IN_VIEW + "=true. " + advice))
                    .toList();
        }
        if (!SpringConfigOrigins.isMain(file)
                || hasBase && SpringConfigOrigins.isAdditionalFile(file.path(), context)) {
            return List.of();
        }
        boolean usesJpa = file.productionProperties().stream()
                .anyMatch(candidate -> JPA_PREFIXES.stream().anyMatch(candidate.key()::startsWith));
        return usesJpa ? List.of(violation(file.path(), OPEN_IN_VIEW
                + " не задано в основном файле. " + advice)) : List.of();
    }

    private boolean packagedConfiguration(ScanContext context) {
        return SpringConfigOrigins.packagedFile(context)
                .filter(file -> !file.productionValues(OPEN_IN_VIEW).isEmpty()
                        || file.productionProperties().stream()
                        .anyMatch(property -> JPA_PREFIXES.stream().anyMatch(property.key()::startsWith)))
                .isPresent();
    }

    private boolean usesJpa(SourceFile sourceFile) {
        return sourceFile.unit().getImports().stream()
                .map(ImportDeclaration::getNameAsString)
                .anyMatch(name -> JPA_PACKAGES.stream().anyMatch(name::startsWith));
    }
}
