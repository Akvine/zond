package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Менеджер определяется для одной операции, включая явный выбор бина и его псевдонимы. */
public final class CacheManagers {
    private static final Set<String> EXTERNAL = Set.of("EhCacheCacheManager", "JCacheCacheManager",
            "HazelcastCacheManager", "InfinispanCacheManager");
    private static final Set<String> BY_VALUE = Set.of("RedisCacheManager", "HazelcastCacheManager",
            "CouchbaseCacheManager", "InfinispanCacheManager");
    private static final Set<String> REMOTE_TYPES = Set.of("redis", "hazelcast", "couchbase", "infinispan");
    private static final Set<String> EXPIRATION = Set.of("expireAfterWrite", "expireAfterAccess", "expireAfter",
            "refreshAfterWrite", "entryTtl", "setTimeToLive", "timeToLiveSeconds", "setDefaultExpiration",
            "setExpiryPolicyFactory", "withExpiry");
    private static final Set<String> BEAN_NAMES = Set.of("name", "value");
    private final Map<String, Policy> named = new HashMap<>();
    private final Policy defaultManager;
    private final boolean customGenerator;

    public record Policy(String id, boolean deferred, boolean expires, boolean rejectsNull, boolean enabled,
            boolean byReference) {
        public boolean ambiguous() {
            return id.equals("?");
        }
    }

    public CacheManagers(Review scan) {
        SpringConditions conditions = SpringConditions.of(scan.context());
        List<Policy> all = new ArrayList<>();
        List<Policy> primary = new ArrayList<>();
        boolean expiration = false;
        boolean generator = false;
        for (ClassOrInterfaceDeclaration type : scan.classes().all()) {
            boolean configurer = type.getImplementedTypes().stream()
                    .anyMatch(i -> i.getNameAsString().equals("CachingConfigurer"));
            if (conditions.match(type) == SpringConditions.Match.NO || TestClasses.isInside(type)) {
                continue;
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (method.getBody().isEmpty()) {
                    continue;
                }
                boolean selected = configurer && method.getNameAsString().equals("cacheManager");
                AnnotationExpr bean = Annotations.find(method, "Bean")
                        .filter(a -> AnnotationOrigin.matches(a, "org.springframework.context.annotation")).orElse(null);
                if (configurer && method.getNameAsString().equals("keyGenerator")) {
                    generator = true;
                }
                if (bean == null && !selected || conditions.match(method) == SpringConditions.Match.NO) {
                    continue;
                }
                String result = LocalTypes.typeName(method.getType());
                if (result.equals("Caffeine") || result.equals("RedisCacheConfiguration")) {
                    expiration |= method.findFirst(MethodCallExpr.class, CacheManagers::expiring).isPresent();
                    continue;
                }
                if (!result.endsWith("CacheManager") && !result.equals("TransactionAwareCacheManagerProxy")) {
                    continue;
                }
                Set<String> names = new LinkedHashSet<>();
                if (bean != null) {
                    for (Expression value : AnnotationValues.expressions(bean, BEAN_NAMES)) {
                        AnnotationValues.text(value, scan.classes()).filter(name -> !name.isBlank()).ifPresent(names::add);
                    }
                }
                if (names.isEmpty()) {
                    names.add(method.getNameAsString());
                }
                Policy policy = factory(names.iterator().next(), method);
                all.add(policy);
                if (selected || Annotations.has(method, "Primary")) {
                    primary.add(policy);
                }
                for (String name : names) {
                    named.merge(name, policy, (existing, added) -> unknown());
                }
            }
        }
        customGenerator = generator;
        if (all.isEmpty()) {
            defaultManager = automatic(conditions, expiration);
        } else if (all.size() == 1) {
            defaultManager = all.getFirst();
        } else {
            defaultManager = primary.size() == 1 ? primary.getFirst() : unknown();
        }
    }

    public Policy resolve(String manager) {
        if (manager.isEmpty()) {
            return defaultManager;
        }
        return named.getOrDefault(manager, new Policy(manager, false, false, false, true, false));
    }

    public Policy injection(String field) {
        return named.getOrDefault(field, defaultManager);
    }

    public boolean customGenerator() {
        return customGenerator;
    }

    private static Policy unknown() {
        return new Policy("?", false, false, false, true, false);
    }

    private static Policy automatic(SpringConditions conditions, boolean expiration) {
        String type = conditions.setting("spring.cache.type").orElse("").toLowerCase(Locale.ROOT);
        String spec = conditions.setting("spring.cache.caffeine.spec").orElse("").toLowerCase(Locale.ROOT);
        boolean redis = type.isEmpty() || type.equals("redis");
        boolean bounded = expiration
                || redis && conditions.setting("spring.cache.redis.time-to-live").map(Evidence::millis).orElse(0L) > 0
                || (type.isEmpty() || type.equals("caffeine")) && (spec.contains("expire") || spec.contains("refresh"))
                || conditions.setting("spring.cache.couchbase.expiration").map(Evidence::millis).orElse(0L) > 0
                || Set.of("jcache", "ehcache", "infinispan", "hazelcast").stream()
                        .anyMatch(provider -> conditions.hasSetting("spring.cache." + provider + ".config"));
        boolean nonNull = redis && conditions.setting("spring.cache.redis.cache-null-values")
                .filter("false"::equalsIgnoreCase).isPresent();
        return new Policy("", false, bounded, nonNull, !type.equals("none"), !REMOTE_TYPES.contains(type));
    }

    private static Policy factory(String id, MethodDeclaration method) {
        List<ReturnStmt> paths = method.findAll(ReturnStmt.class, statement ->
                !Nodes.isInNestedScope(statement, method) && !ConstantValues.isUnreachable(statement, method));
        if (paths.size() != 1 || paths.getFirst().getExpression().isEmpty()) {
            return new Policy(id, false, false, false, true, false);
        }
        ReturnStmt exit = paths.getFirst();
        Expression returned = Nodes.unwrap(exit.getExpression().orElseThrow());
        VariableDeclarator local = LocalTypes.stableLocal(returned).orElse(null);
        Expression initializer = local == null ? returned : local.getInitializer().orElse(returned);
        Set<String> implementations = new LinkedHashSet<>();
        implementations.add(LocalTypes.typeName(method.getType()));
        for (ObjectCreationExpr creation : initializer.findAll(ObjectCreationExpr.class)) {
            implementations.add(creation.getType().getNameAsString());
        }
        List<MethodCallExpr> setup = new ArrayList<>(initializer.findAll(MethodCallExpr.class));
        if (local != null) {
            Evidence.inside(method)
                    .filter(call -> Evidence.before(call, exit) && !Branches.isConditionalBefore(call, exit))
                    .filter(call -> call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == local)
                    .forEach(setup::add);
        }
        boolean deferred = implementations.contains("TransactionAwareCacheManagerProxy");
        boolean expires = implementations.stream().anyMatch(EXTERNAL::contains);
        boolean rejectsNull = false;
        boolean reference = implementations.stream().noneMatch(BY_VALUE::contains);
        for (MethodCallExpr call : setup) {
            String name = call.getNameAsString();
            if (name.equals("setStoreByValue") && call.getArguments().size() == 1) {
                reference &= ConstantValues.condition(call.getArgument(0)).filter(value -> !value).isPresent();
            } else if (name.equals("builder") && Evidence.receiver(call).endsWith("RedisCacheManager")) {
                reference = false;
            } else if (name.equals("transactionAware") && call.getArguments().isEmpty()) {
                deferred = true;
            } else if (name.equals("setTransactionAware") && call.getArguments().size() == 1) {
                deferred = ConstantValues.condition(call.getArgument(0)).orElse(false);
            } else if (name.equals("disableCachingNullValues")) {
                rejectsNull = true;
            } else if (name.equals("setAllowNullValues") && call.getArguments().size() == 1) {
                rejectsNull = ConstantValues.condition(call.getArgument(0)).filter(value -> !value).isPresent();
            }
            expires |= expiring(call);
        }
        return new Policy(id, deferred, expires, rejectsNull, !implementations.contains("NoOpCacheManager"), reference);
    }

    private static boolean expiring(MethodCallExpr call) {
        if (!EXPIRATION.contains(call.getNameAsString()) || call.getArguments().isEmpty()) {
            return false;
        }
        if (!Evidence.named(call, "entryTtl", "setDefaultExpiration")) {
            return true;
        }
        Expression ttl = Nodes.unwrap(call.getArgument(0));
        if (ttl instanceof MethodCallExpr duration && duration.getNameAsString().startsWith("of")
                && duration.getArguments().size() == 1) {
            ttl = Nodes.unwrap(duration.getArgument(0));
        }
        return !ttl.toString().endsWith("Duration.ZERO")
                && ConstantValues.evaluate(ttl).filter(Number.class::isInstance)
                        .map(Number.class::cast).map(value -> value.longValue() > 0).orElse(true);
    }
}
