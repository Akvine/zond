package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import static ru.akvine.zond.rules.support.Evidence.target;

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
        Map<String, String> aliases = TransactionFacts.managerAliases(scan);
        SpringConditions conditions = SpringConditions.of(scan.context());
        List<Binding> bindings = new ArrayList<>();
        for (ClassOrInterfaceDeclaration config : scan.classes().all()) {
            AnnotationExpr annotation = Annotations.find(config, "EnableJpaRepositories").orElse(null);
            if (annotation == null || conditions.match(config) == SpringConditions.Match.NO) {
                continue;
            }
            String manager = AnnotationValues.expressions(annotation, Set.of("transactionManagerRef")).stream()
                    .findFirst().flatMap(value -> AnnotationValues.text(value, scan.classes())).orElse("");
            if (manager.isBlank() || manager.contains("$")) {
                continue;
            }
            for (String pkg : SpringConditions.values(annotation, "basePackages", "value")) {
                if (PACKAGE_NAME.matcher(pkg).matches()) {
                    bindings.add(new Binding(pkg, aliases.getOrDefault(manager, manager)));
                }
            }
        }
        if (bindings.isEmpty()) {
            return;
        }
        scan.methods().filter(method -> method.getBody().isPresent()).forEach(method -> {
            String actual = TransactionFacts.namedManager(method);
            if (!actual.isEmpty() && conditions.match(method) != SpringConditions.Match.NO
                    && method.findAncestor(ClassOrInterfaceDeclaration.class)
                            .filter(owner -> conditions.match(owner) == SpringConditions.Match.NO).isEmpty()) {
                inspectWrites(scan, method, bindings, aliases.getOrDefault(actual, actual), new IdentityHashMap<>(), 0);
            }
        });
    }

    public record Binding(String prefix, String manager) {
    }

    public void inspectWrites(Review scan, MethodDeclaration method, List<Binding> bindings, String actual,
                              Map<MethodDeclaration, Integer> seen, int depth) {
        if (depth > 6 || seen.getOrDefault(method, Integer.MAX_VALUE) <= depth) {
            return;
        }
        seen.put(method, depth);
        for (MethodCallExpr call : Evidence.inside(method).toList()) {
            if (CodeContexts.isDeferred(call) || TransactionScopes.enclosingCallback(call).isPresent()) {
                continue;
            }
            if (Evidence.writes(call)) {
                String repository = call.getScope().flatMap(scope -> RepositoryEntities.repositoryOf(scope, scan.classes()))
                        .flatMap(type -> type.getFullyQualifiedName()).orElse("");
                Set<String> managers = new HashSet<>();
                for (Binding binding : bindings) {
                    if (repository.startsWith(binding.prefix() + ".")) {
                        managers.add(binding.manager());
                    }
                }
                if (managers.size() == 1 && !managers.contains(actual)) {
                    scan.report(call, "Для " + repository + " задан " + managers.iterator().next()
                            + ", у вызывающего метода " + actual);
                }
                continue;
            }
            MethodDeclaration next = target(scan, call).orElse(null);
            if (next == null || next.getBody().isEmpty() || TransactionScopes.leavesTransaction(call, next)
                    || TransactionScopes.throughProxy(call, next) && TransactionalAnnotations.findEffective(next).isPresent()) {
                continue;
            }
            inspectWrites(scan, next, bindings, actual, seen, depth + 1);
        }
    }
}
