package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;

import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class WrongTransactionManagerRule extends EnterpriseRule {
    private static final Pattern PACKAGE_NAME = Pattern.compile("[\\w.]+");

    public WrongTransactionManagerRule() {
        super(RuleCodes.WRONG_TRANSACTION_MANAGER_RULE_CODE,
                "Менеджер транзакции отличается от указанного для репозитория",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        for (ClassOrInterfaceDeclaration config : scan.classes().all()) {
            String manager = annotation(config, "EnableJpaRepositories", "transactionManagerRef");
            String pkg = annotation(config, "EnableJpaRepositories", "basePackages");
            if (manager.isBlank() || !PACKAGE_NAME.matcher(pkg).matches()) {
                continue;
            }
            scan.methods().filter(m -> !TransactionFacts.manager(m).isBlank()
                    && !TransactionFacts.manager(m).equals(manager)).flatMap(Evidence::inside)
                    .filter(Evidence::writes).filter(c -> !CodeContexts.isDeferred(c))
                    .filter(c -> c.getScope().flatMap(s -> RepositoryEntities.repositoryOf(s, scan.classes()))
                            .flatMap(t -> t.getFullyQualifiedName()).filter(n -> n.startsWith(pkg + ".")).isPresent())
                    .forEach(c -> scan.report(c, "Для пакета " + pkg + " задан " + manager
                            + ", у вызывающего метода " + TransactionFacts.manager(method(c).orElseThrow())));
        }
    }
}
