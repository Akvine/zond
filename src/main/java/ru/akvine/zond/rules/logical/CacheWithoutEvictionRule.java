package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.cache.CacheOperations;
import ru.akvine.zond.rules.support.cache.CacheOperations.Operation;
import ru.akvine.zond.rules.support.cache.CacheOperations.Region;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class CacheWithoutEvictionRule extends EnterpriseRule {
    private static final Set<String> INVALIDATION = Set.of("evict", "evictIfPresent", "clear", "invalidate", "put");
    private static final Set<String> REGION_NAMES = Set.of("value", "cacheNames");

    public CacheWithoutEvictionRule() {
        super(RuleCodes.CACHE_WITHOUT_EVICTION_RULE_CODE,
                "Для кеша не найдено обновления записей или срока жизни",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CacheOperations model = CacheOperations.of(scan);
        Map<Region, Operation> readers = new LinkedHashMap<>();
        Set<Region> updated = new HashSet<>();
        for (Operation operation : model.all()) {
            if (!operation.active() || operation.manager().expires() || operation.manager().ambiguous()
                    || operation.customResolver()) {
                continue;
            }
            List<Region> regions = operation.regions();
            if (regions.isEmpty()) {
                regions = symbolicRegions(operation);
            }
            if (operation.kind().equals(CacheOperations.READ)) {
                regions.forEach(region -> readers.putIfAbsent(region, operation));
            } else {
                updated.addAll(regions);
            }
        }
        if (readers.isEmpty()) {
            return;
        }
        Set<String> dynamic = new HashSet<>();
        scan.calls("getCache").filter(this::cacheAccess).filter(this::invalidated).forEach(call -> {
            String manager = model.injection(Evidence.receiver(call)).id();
            String name = AnnotationValues.text(call.getArgument(0), scan.classes()).orElse("");
            if (name.isEmpty()) {
                dynamic.add(manager);
            } else {
                updated.add(new Region(manager, name));
            }
        });
        readers.forEach((region, operation) -> {
            if (!updated.contains(region) && !dynamic.contains(region.manager())) {
                String name = region.name();
                String display = name.startsWith("@") ? name.substring(name.lastIndexOf('.') + 1) : name;
                scan.report(operation.annotation(), "Кеш '" + display + "' наполняется в методе '"
                        + operation.method().getNameAsString()
                        + "'. Проверьте устаревание данных, внешний сброс и настройки срока жизни у выбранного менеджера.");
            }
        });
    }

    private List<Region> symbolicRegions(Operation operation) {
        return AnnotationValues.expressions(operation.annotation(), REGION_NAMES).stream()
                .filter(name -> name.isFieldAccessExpr() || name.isNameExpr())
                .map(name -> new Region(operation.manager().id(), "@." + name)).toList();
    }

    private boolean cacheAccess(MethodCallExpr lookup) {
        if (lookup.getArguments().size() != 1 || TestClasses.isInside(lookup)) {
            return false;
        }
        String type = Evidence.receiverType(lookup);
        return type.endsWith("CacheManager") || type.equals("TransactionAwareCacheManagerProxy")
                || type.isBlank() && Evidence.receiver(lookup).endsWith("cacheManager");
    }

    private boolean invalidated(MethodCallExpr lookup) {
        if (lookup.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == lookup && INVALIDATION.contains(call.getNameAsString())) {
            return true;
        }
        VariableDeclarator local = Evidence.assigned(lookup).orElse(null);
        return local != null && Evidence.method(lookup).stream().flatMap(Evidence::inside)
                .filter(c -> INVALIDATION.contains(c.getNameAsString()) && Evidence.before(lookup, c))
                .anyMatch(c -> c.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == local);
    }
}
